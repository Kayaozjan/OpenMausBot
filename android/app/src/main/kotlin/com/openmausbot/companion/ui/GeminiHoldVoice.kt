package com.openmausbot.companion.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.openmausbot.companion.R
import com.openmausbot.companion.core.GeminiRelayFailure
import com.openmausbot.companion.core.GeminiRelaySession
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun rememberGeminiHoldVoice(threadId: String): GeminiHoldVoice {
    val session = LocalCompanion.current.session
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val voice = remember(threadId, session) { GeminiHoldVoice(scope) { session.openGeminiRelay(false) } }
    DisposableEffect(owner, voice) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) voice.stop()
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer); voice.stop() }
    }
    return voice
}

@Composable
internal fun GeminiHoldMic(voice: GeminiHoldVoice, onFocus: () -> Unit, tint: Color) {
    val context = LocalContext.current
    val currentFocus by rememberUpdatedState(onFocus)
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        voice.status = if (allowed) "برای صحبت میکروفون را نگه دار." else "مجوز میکروفون داده نشد."
    }
    Box(
        Modifier.size(44.dp)
            .semantics {
                contentDescription = "میکروفون؛ برای صحبت نگه دار"
                role = Role.Button
                if (voice.held) stateDescription = "در حال شنیدن"
            }
            .pointerInput(voice, context, permission) {
                detectTapGestures(onPress = {
                    currentFocus()
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        permission.launch(Manifest.permission.RECORD_AUDIO)
                        return@detectTapGestures
                    }
                    val turn = voice.press()
                    var released = false
                    try { released = tryAwaitRelease() }
                    finally { if (turn != null) voice.release(turn, released) }
                })
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(32.dp).background(
                if (voice.held) Color.Red.copy(alpha = 0.18f) else tint.copy(alpha = 0.12f),
                CircleShape,
            ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_mic), contentDescription = null,
                tint = if (voice.held) Color.Red else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(16.dp))
        }
    }
}

/** UI state and session lifecycle are Main-confined. Mic and audio device IO are not. */
internal class GeminiHoldVoice(
    private val scope: CoroutineScope,
    private val connect: suspend () -> GeminiRelaySession,
) {
    internal class Turn {
        val held = AtomicBoolean(true)
        val input = Channel<ByteArray>(120)
        val output = Channel<ByteArray>(100)
        var capture: Job? = null
    }

    var status by mutableStateOf<String?>(null)
    var held by mutableStateOf(false)
        private set
    private var active: Turn? = null
    private var session: Job? = null
    private var queue: Channel<Turn>? = null
    private var generation = 0

    fun press(): Turn? {
        if (active != null) return null
        val turn = Turn()
        active = turn
        held = true
        status = "در حال شنیدن…"
        val pipe = queue ?: Channel<Turn>(1).also { next ->
            queue = next
            val epoch = ++generation
            session = scope.launch { runSession(next, epoch) }
        }
        if (!pipe.trySend(turn).isSuccess) {
            stop()
            status = "اتصال صوتی برقرار نشد."
            return null
        }
        turn.capture = scope.launch {
            try { recordGeminiHold(turn) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (active === turn) {
                    stop()
                    status = "میکروفون آماده نیست یا اتصال کند است."
                }
                return@launch
            }
            if (active === turn && held) {
                held = false
                status = "در انتظار پاسخ…"
            }
        }
        return turn
    }

    fun release(turn: Turn, send: Boolean) {
        if (active !== turn) return
        if (!send) { stop(); return }
        turn.held.set(false)
        held = false
        status = "در انتظار پاسخ…"
    }

    fun stop() {
        ++generation
        active?.let(::discard)
        active = null
        queue?.cancel()
        queue = null
        session?.cancel()
        session = null
        held = false
        status = null
    }

    private fun discard(turn: Turn) {
        turn.held.set(false)
        turn.capture?.cancel()
        turn.input.cancel()
        turn.output.cancel()
    }

    private suspend fun runSession(pipe: Channel<Turn>, epoch: Int) {
        var relay: GeminiRelaySession? = null
        try {
            val connected = withTimeout(12_000) { connect() }
            relay = connected
            coroutineScope {
                val ready = CompletableDeferred<Unit>()
                var replying: Turn? = null
                val reader = launch {
                    connected.events.collect { event ->
                        val frame = event.frame ?: return@collect
                        if (frame.connected) ready.complete(Unit)
                        if (frame.goAway) throw GeminiRelayFailure("RELAY-CLOSED")
                        val current = replying ?: return@collect
                        for (pcm in frame.pcm) {
                            if (!current.output.trySend(pcm).isSuccess) throw GeminiRelayFailure("OUTPUT-BACKPRESSURE")
                        }
                        if (frame.turnComplete || frame.interrupted) {
                            replying = null
                            current.output.close()
                        }
                    }
                    throw GeminiRelayFailure("RELAY-CLOSED")
                }
                try {
                    withTimeout(15_000) { ready.await() }
                    for (turn in pipe) {
                        if (active !== turn) continue
                        replying = turn
                        var sent = false
                        // Capture begins on finger-down; bounded input can bridge provider setup.
                        // Release goes on the wire after the last audio POST completes.
                        withTimeout(40_000) {
                            for (pcm in turn.input) {
                                connected.sendAudio(pcm)
                                sent = true
                            }
                            if (sent) {
                                connected.releaseAudio()
                                if (active === turn) status = "در حال پخش پاسخ…"
                                playGeminiReply(turn.output)
                            }
                        }
                        replying = null
                        discard(turn)
                        if (active === turn) {
                            active = null
                            held = false
                            status = null
                        }
                    }
                } finally { reader.cancel() }
            }
        } catch (_: TimeoutCancellationException) {
            if (epoch == generation) status = "پاسخ صوتی نرسید. دوباره امتحان کن."
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (epoch == generation) status = "ارتباط صوتی برقرار نشد. اتصال به رایانه را بررسی کن."
        } finally {
            if (epoch == generation) {
                val idle = active == null
                active?.let(::discard)
                active = null
                queue = null
                session = null
                held = false
                if (idle) status = null
            }
            // Canceling the authenticated event stream closes the relay server-side.
            relay?.let { current ->
                withContext(NonCancellable) {
                    withTimeoutOrNull(1_500) { runCatching { current.close() } }
                }
            }
        }
    }
}

@SuppressLint("MissingPermission")
private suspend fun recordGeminiHold(turn: GeminiHoldVoice.Turn) = withContext(Dispatchers.IO) {
    if (!turn.held.get()) { turn.input.close(); return@withContext }
    val buffer = AudioRecord.getMinBufferSize(16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
    check(buffer > 0)
    val record = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16_000, AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT, maxOf(12_800, buffer))
    try {
        check(record.state == AudioRecord.STATE_INITIALIZED)
        if (!turn.held.get()) return@withContext
        record.startRecording()
        check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        val pcm = ByteArray(6400)
        val end = SystemClock.elapsedRealtime() + 25_000
        var offset = 0
        while (turn.held.get() && SystemClock.elapsedRealtime() < end && isActive) {
            val n = record.read(pcm, offset, pcm.size - offset, AudioRecord.READ_NON_BLOCKING)
            check(n >= 0 && n % 2 == 0)
            offset += n
            if (offset >= pcm.size) {
                check(turn.input.trySend(pcm.copyOf()).isSuccess)
                offset = 0
            } else if (n == 0) delay(5)
        }
        if (offset > 0 && isActive) check(turn.input.trySend(pcm.copyOf(offset)).isSuccess)
    } finally {
        runCatching { record.stop() }
        record.release()
        turn.input.close()
    }
}

private suspend fun playGeminiReply(packets: Channel<ByteArray>) = withContext(Dispatchers.IO) {
    val buffer = AudioTrack.getMinBufferSize(24_000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
    check(buffer > 0)
    val track = AudioTrack.Builder().setAudioAttributes(
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    ).setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(24_000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
        .setBufferSizeInBytes(maxOf(4800, buffer)).setTransferMode(AudioTrack.MODE_STREAM)
        .build()
    try {
        check(track.state == AudioTrack.STATE_INITIALIZED)
        track.play()
        var bytes = 0
        for (pcm in packets) {
            var offset = 0
            while (offset < pcm.size && isActive) {
                val n = track.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                check(n >= 0)
                if (n == 0) delay(4) else { offset += n; bytes += n }
            }
        }
        // AudioTrack can still hold the tail after the provider's final frame.
        withTimeoutOrNull(1_500) {
            while (track.playbackHeadPosition < bytes / 2 && isActive) delay(12)
        }
    } finally {
        runCatching { track.stop() }
        track.release()
    }
}

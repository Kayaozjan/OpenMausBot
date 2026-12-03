package com.openmausbot.companion.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.openmausbot.companion.core.GeminiLiveGrant
import com.openmausbot.companion.core.GeminiLiveTransport
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel

@Composable
internal fun GeminiPreviewCall(onDismiss: () -> Unit) {
    val session = LocalCompanion.current.session
    val owner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var status by remember { mutableStateOf("پیش‌نمایش مکالمه با Gemini") }
    fun stop() { job?.cancel(); job = null }
    fun start() {
        if (job?.isActive == true || !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        status = "در حال اتصال"
        job = scope.launch {
            try {
                val grant = session.geminiLiveGrant()
                runGeminiAudio(grant) { scope.launch { status = "متصل؛ صحبت کن" } }
                status = "تماس پایان یافت"
            } catch (e: CancellationException) {
                throw e
            } catch (e: GeminiQaFailure) {
                status = "تماس برقرار نشد (" + e.code + ")"
            } catch (_: Exception) {
                status = "تماس برقرار نشد. مجوز صدا و فعال بودن Gemini روی رایانه را بررسی کن."
            }
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) start() else status = "مجوز میکروفون داده نشد"
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) stop() }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer); stop() }
    }
    BackHandler { stop(); onDismiss() }
    Column(Modifier.padding(12.dp)) {
        Text(status)
        Text("در این آزمون، صدا به گوگل ارسال می‌شود. هیچ سفارش یا دسترسی ERP فعال نیست.")
        Row {
            TextButton(onClick = {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) start()
                else permission.launch(Manifest.permission.RECORD_AUDIO)
            }, enabled = job?.isActive != true) { Text("شروع مکالمهٔ آزمایشی") }
            TextButton(onClick = { stop(); onDismiss() }) { Text("بستن") }
        }
    }
}

private class GeminiQaFailure(val code: String) : Exception()

@SuppressLint("MissingPermission")
private suspend fun runGeminiAudio(grant: GeminiLiveGrant, onReady: () -> Unit) = withContext(Dispatchers.IO) {
    val ready = CompletableDeferred<Unit>()
    val ended = CompletableDeferred<Unit>()
    val audio = Channel<Pair<Int, ByteArray>>(12, BufferOverflow.DROP_OLDEST)
    val epoch = AtomicInteger()
    val transport = GeminiLiveTransport({ frame ->
        if (frame.connected) ready.complete(Unit)
        if (frame.interrupted) epoch.incrementAndGet()
        val seq = epoch.get()
        for (pcm in frame.pcm) audio.trySend(seq to pcm)
    }, {
        ready.completeExceptionally(IllegalStateException("Live connection closed"))
        ended.complete(Unit)
    }, { code -> ready.completeExceptionally(GeminiQaFailure(code)) })
    var mic: AudioRecord? = null
    var sink: AudioTrack? = null
    try {
        transport.start(grant)
        if (withTimeoutOrNull(15_000) { ready.await(); true } != true) throw GeminiQaFailure("SETUP-TIMEOUT")
        val recordBuffer = AudioRecord.getMinBufferSize(16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val playBuffer = AudioTrack.getMinBufferSize(24_000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (recordBuffer <= 0 || playBuffer <= 0) throw GeminiQaFailure("AUDIO-BUFFER")
        val record = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16_000, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(3200, recordBuffer)).also { mic = it }
        val track = AudioTrack.Builder().setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        ).setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(24_000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(4800, playBuffer)).setTransferMode(AudioTrack.MODE_STREAM)
            .build().also { sink = it }
        if (record.state != AudioRecord.STATE_INITIALIZED || track.state != AudioTrack.STATE_INITIALIZED) throw GeminiQaFailure("AUDIO-INIT")
        track.play()
        record.startRecording()
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw GeminiQaFailure("MIC-START")
        onReady()
        coroutineScope {
            val capture = launch {
                val buf = ByteArray(640)
                while (isActive) {
                    val n = record.read(buf, 0, buf.size, AudioRecord.READ_NON_BLOCKING)
                    check(n >= 0)
                    val even = n and 1.inv()
                    if (even > 0) {
                        if (!transport.microphone(buf.copyOf(even))) break
                    } else delay(6)
                }
                ended.complete(Unit)
            }
            val playback = launch {
                var flushed = epoch.get()
                while (isActive) {
                    val current = epoch.get()
                    if (flushed != current) { track.pause(); track.flush(); track.play(); flushed = current }
                    val frame = audio.tryReceive().getOrNull()
                    if (frame == null) { delay(5); continue }
                    val (generation, pcm) = frame
                    var offset = 0
                    while (isActive && generation == epoch.get() && offset < pcm.size) {
                        val n = track.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                        check(n >= 0)
                        if (n == 0) delay(4) else offset += n
                    }
                }
            }
            try { withTimeoutOrNull(5 * 60_000L) { ended.await() } }
            finally { capture.cancel(); playback.cancel() }
        }
    } finally {
        transport.close()
        audio.cancel()
        mic?.let { runCatching { it.stop() }; it.release() }
        sink?.let { runCatching { it.stop() }; it.release() }
    }
}

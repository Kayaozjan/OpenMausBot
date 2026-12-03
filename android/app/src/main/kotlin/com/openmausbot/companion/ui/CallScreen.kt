package com.openmausbot.companion.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import com.openmausbot.companion.R
import com.openmausbot.companion.audio.CallSpeaker
import com.openmausbot.companion.core.Bot
import com.openmausbot.companion.core.Chat
import com.openmausbot.companion.core.Message
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Call mode — the bot on the line, on the phone. The port of
 * `ios/App/CallView.swift`, and deliberately HALF-DUPLEX for the same reason:
 * the microphone is live only while the bot is not speaking. Interrupting is
 * a tap instead.
 *
 * Turn-taking is the silence endpointer in [com.openmausbot.companion.dictation.SpeechDictation.listenForTurn]:
 * the turn ends [CallRules.ENDPOINT_GAP_MILLIS] after the transcript last
 * changed. Waiting is narrated — every activity chip the harness phrases for
 * a voice is read as it lands — so an agent turn of tool calls sounds like
 * someone working rather than a dropped call. Approvals and questions are
 * announced, not answered by voice; answering them happens in the chat.
 */
@Composable
internal fun CallScreen(bot: Bot, onDismiss: () -> Unit) {
    var gemini by remember { mutableStateOf(false) }
    if (gemini) GeminiPreviewCall(onDismiss = onDismiss)
    else LegacyCallScreen(bot, onDismiss) { gemini = true }
}

@Composable
private fun LegacyCallScreen(bot: Bot, onDismiss: () -> Unit, onGeminiPreview: () -> Unit) {
    val environment = LocalCompanion.current
    val session = environment.session
    val microphone = environment.dictation
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val speaker = remember { CallSpeaker(context) }
    val state by session.state.collectAsState()
    val current = state.bot(bot.id)?.takeIf { it.threadId == bot.threadId } ?: bot
    val messages = remember(state, current.threadId) { state.visibleTranscript(current.threadId) }
    val transcript by microphone.transcript.collectAsState()
    val microphoneError by microphone.error.collectAsState()
    val speaking by speaker.isSpeaking.collectAsState()
    val listening by microphone.isListening.collectAsState()
    val starting by microphone.isStarting.collectAsState()
    val ready by microphone.readyForSpeech.collectAsState()
    val inputLevel by microphone.inputLevel.collectAsState()
    val sendError by session.actionErrorFlow.collectAsState()
    val persian = true

    var phase by remember { mutableStateOf(CallPhase.LISTENING) }
    var note by remember { mutableStateOf<String?>(null) }
    // Everything already on screen when the call starts has been read or
    // ignored — a call must not open by reciting the backlog.
    val spokenIds = remember { mutableSetOf<String>() }
    val announcedRequests = remember { mutableSetOf<String>() }
    var started by remember { mutableStateOf(false) }
    var sayGeneration by remember { mutableStateOf(0) }

    fun listen() {
        phase = CallPhase.LISTENING
        note = null
        microphone.listenForTurn(CallRules.ENDPOINT_GAP_MILLIS, preferredLanguage = if (persian) "fa-IR" else null) { heard ->
            val said = heard.trim()
            if (said.isEmpty()) {
                listen()
            } else {
                phase = CallPhase.SENDING
                scope.launch { session.send(said, Chat.BotChat(current)) }
            }
        }
    }

    /**
     * Speak with the microphone closed, then return whether this call is
     * still the one that asked (an interrupt or hang-up bumps the generation).
     */
    suspend fun say(text: String): Boolean {
        sayGeneration += 1
        val mine = sayGeneration
        phase = CallPhase.SPEAKING
        microphone.stop()
        return try {
            val prepared = session.prepareSpeech(text, current.voice)
            if (!prepared.ready) {
                note = CallRules.noVoiceNote(current.name)
                return sayGeneration == mine
            }
            val clips = ArrayList<ByteArray>(prepared.utterances.size)
            for (utterance in prepared.utterances) {
                if (sayGeneration != mine) return false
                clips += session.speak(utterance, current.voice)
            }
            if (sayGeneration != mine) return false
            val played = speaker.speak(clips)
            if (!played && sayGeneration == mine) note = "Audio playback failed."
            sayGeneration == mine
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            note = error.message ?: "Couldn't speak that."
            sayGeneration == mine
        }
    }

    fun sayThenListen(text: String) {
        scope.launch {
            val stillMine = say(text)
            if (stillMine && phase == CallPhase.SPEAKING) listen()
        }
    }

    LaunchedEffect(Unit) {
        if (started) return@LaunchedEffect
        started = true
        spokenIds += messages.map { it.id }
        if (current.busy == true) phase = CallPhase.WORKING else listen()
    }

    LaunchedEffect(messages, current.busy) {
        if (!started) return@LaunchedEffect
        val fresh = messages.filter { it.id !in spokenIds }
        spokenIds += fresh.map { it.id }
        val pendingCard = messages.lastOrNull { it.card?.isPending == true }
        when (val action = CallRules.react(
            name = current.name,
            fresh = fresh,
            pendingCard = pendingCard,
            announced = announcedRequests,
            phase = phase,
            busy = current.busy == true,
            speakerSpeaking = speaking,
        )) {
            is CallAction.Announce -> {
                pendingCard?.card?.requestId?.let { announcedRequests += it }
                sayThenListen(action.text)
            }
            is CallAction.SayReply -> sayThenListen(action.text)
            is CallAction.SayChip -> scope.launch {
                val stillMine = say(action.text)
                if (stillMine && phase == CallPhase.SPEAKING) phase = CallPhase.WORKING
            }
            CallAction.StopListeningAndWork -> {
                microphone.stop()
                phase = CallPhase.WORKING
            }
            CallAction.Listen -> listen()
            CallAction.None -> Unit
        }
    }

    LaunchedEffect(microphoneError) {
        if (microphoneError != null) note = "میکروفون یا تشخیص فارسی آماده نیست. مجوز صدا را بررسی و دوباره تلاش کن."
    }
    LaunchedEffect(sendError) {
        if (sendError != null && phase == CallPhase.SENDING) {
            note = "ارسال پیام صوتی ناموفق بود. پاسخ سرویس را در چت بررسی کن."
            phase = CallPhase.LISTENING
        }
    }

    fun hangUp() {
        sayGeneration += 1
        microphone.stop()
        speaker.stop()
        onDismiss()
    }

    fun interrupt() {
        if (phase != CallPhase.SPEAKING) return
        sayGeneration += 1
        speaker.stop()
        listen()
    }

    DisposableEffect(Unit) {
        onDispose {
            microphone.stop()
            speaker.stop()
        }
    }

    // Keep the conversation visible. Only this compact card is inserted above
    // the composer; RMS is a live device signal, not a fabricated listening pulse.
    val breath by rememberInfiniteTransition(label = "voiceReply").animateFloat(
        initialValue = 1f,
        targetValue = 1.12f,
        animationSpec = infiniteRepeatable(tween(450), RepeatMode.Reverse),
        label = "speaking",
    )
    val targetScale = if (speaking) breath else if (listening) 1f + inputLevel * 0.22f else 1f
    val scale by animateFloatAsState(targetScale, tween(120), label = "micLevel")
    val retry = phase == CallPhase.LISTENING && !listening && !starting
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 3.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(18.dp))
            .padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MausAvatar(
            color = current.color,
            size = 44.dp,
            state = when {
                speaking -> MausState.EXCITED
                listening -> MausState.LISTENING
                phase == CallPhase.WORKING -> MausState.THINKING
                else -> MausState.IDLE
            },
            animated = speaking || listening,
            modifier = Modifier.graphicsLayer { scaleX = scale; scaleY = scale },
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(current.name, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1)
            Text(
                when {
                    retry -> "برای شروع دوباره لمس کن"
                    starting || (phase == CallPhase.LISTENING && !ready) -> "آماده‌سازی میکروفون"
                    else -> CallRules.voicePhaseText(phase, current.name, persian, listening && ready, speaking)
                },
                fontSize = 12.sp,
                color = secondaryTint,
            )
            if (listening && transcript.isNotBlank()) {
                Text(transcript, fontSize = 13.sp, maxLines = 2)
            }
            note?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 11.sp, maxLines = 3) }
            androidx.compose.material3.TextButton(onClick = { sayGeneration += 1; microphone.stop(); speaker.stop(); onGeminiPreview() }) { Text("آزمون Gemini") }
        }
        if (retry || phase == CallPhase.SPEAKING) {
            TouchTarget(
                onClick = { if (retry) listen() else interrupt() },
                contentDescription = if (retry) "شروع دوباره شنیدن" else "قطع صحبت و شنیدن",
                size = 44.dp,
            ) {
                Icon(
                    painter = painterResource(if (retry) R.drawable.ic_mic else R.drawable.ic_pan_tool),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        TouchTarget(onClick = ::hangUp, size = 44.dp, contentDescription = "پایان تماس صوتی") {
            Box(
                modifier = Modifier.size(32.dp).background(Color(0xFFD94B52), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_voice_close),
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}
package com.openmausbot.companion.core

/** Single-call gate shared by a live microphone and provider playback transport. */
internal class GeminiLiveStreamGate {
    private enum class State { WAITING, READY, CLOSED }
    private var state = State.WAITING

    @Synchronized fun receive(frame: GeminiVoiceWire.Frame): GeminiVoiceWire.Frame? {
        if (state == State.CLOSED) return null
        if (frame.goAway) {
            state = State.CLOSED
            return GeminiVoiceWire.Frame(goAway = true, resumeHandle = frame.resumeHandle)
        }
        if (state == State.WAITING) {
            if (!frame.connected) return null
            state = State.READY
            return GeminiVoiceWire.Frame(connected = true)
        }
        // An interruption invalidates any audio queued in the same provider frame.
        return if (frame.interrupted) frame.copy(pcm = emptyList()) else frame
    }

    @Synchronized fun microphone(pcm: ByteArray): String? =
        if (state == State.READY) GeminiVoiceWire.microphone(pcm).toString() else null

    @Synchronized fun close() { state = State.CLOSED }
}
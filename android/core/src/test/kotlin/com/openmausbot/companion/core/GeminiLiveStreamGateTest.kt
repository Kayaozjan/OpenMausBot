package com.openmausbot.companion.core

import kotlin.test.*

class GeminiLiveStreamGateTest {
    @Test fun microphoneAndPlaybackWaitForSetup() {
        val gate = GeminiLiveStreamGate()
        val bytes = byteArrayOf(1, 2)
        assertNull(gate.microphone(bytes))
        assertNull(gate.receive(GeminiVoiceWire.Frame(pcm = listOf(bytes))))
        assertTrue(gate.receive(GeminiVoiceWire.Frame(connected = true))!!.connected)
        assertNotNull(gate.microphone(bytes))
        assertContentEquals(bytes, gate.receive(GeminiVoiceWire.Frame(pcm = listOf(bytes)))!!.pcm.single())
    }

    @Test fun interruptionDropsStaleAudio() {
        val gate = GeminiLiveStreamGate()
        gate.receive(GeminiVoiceWire.Frame(connected = true))
        val result = gate.receive(GeminiVoiceWire.Frame(interrupted = true, pcm = listOf(byteArrayOf(1, 2))))!!
        assertTrue(result.interrupted)
        assertTrue(result.pcm.isEmpty())
    }

    @Test fun goAwayStopsAudioAndKeepsResumeHandle() {
        val gate = GeminiLiveStreamGate()
        gate.receive(GeminiVoiceWire.Frame(connected = true))
        val result = gate.receive(GeminiVoiceWire.Frame(goAway = true, resumeHandle = "resume"))!!
        assertTrue(result.goAway)
        assertEquals("resume", result.resumeHandle)
        assertNull(gate.microphone(byteArrayOf(1, 2)))
        assertNull(gate.receive(GeminiVoiceWire.Frame(connected = true)))
    }

    @Test fun closeRejectsLateCallbacks() {
        val gate = GeminiLiveStreamGate()
        gate.close()
        assertNull(gate.receive(GeminiVoiceWire.Frame(connected = true)))
        assertNull(gate.microphone(byteArrayOf(1, 2)))
    }
}
package com.openmausbot.companion.audio

import kotlin.test.*
import kotlinx.coroutines.runBlocking

class CallSpeakerTest {
    private class Focus(private val granted: Boolean) : PreviewAudioFocus {
        override fun request(onInterrupted: () -> Unit) = granted
        override fun abandon() {}
    }
    private class Engine(private val mode: Int) : PreviewAudioEngine {
        override var onCompletion: (() -> Unit)? = null
        override var onError: (() -> Unit)? = null
        var releases = 0
        override fun start(data: ByteArray): Boolean {
            if (mode == 0) return false
            if (mode == 1) onError?.invoke() else onCompletion?.invoke()
            return true
        }
        override fun stop() {}
        override fun release() { releases++ }
    }
    @Test fun deniedFocusDoesNotStartPlayback() = runBlocking {
        var created = 0
        val speaker = CallSpeaker({ created++; Engine(2) }, Focus(false))
        assertFalse(speaker.speak(listOf(byteArrayOf(1))))
        assertEquals(0, created)
        assertFalse(speaker.isSpeaking.value)
    }
    @Test fun failedStartAndDecodeAreNotReportedAsSuccess() = runBlocking {
        for (mode in listOf(0, 1)) {
            val engine = Engine(mode)
            val speaker = CallSpeaker({ engine }, Focus(true))
            assertFalse(speaker.speak(listOf(byteArrayOf(1))))
            assertEquals(1, engine.releases)
            assertFalse(speaker.isSpeaking.value)
        }
    }
    @Test fun successfulPlaybackReturnsTrue() = runBlocking {
        val engine = Engine(2)
        val speaker = CallSpeaker({ engine }, Focus(true))
        assertTrue(speaker.speak(listOf(byteArrayOf(1))))
        assertEquals(1, engine.releases)
    }
}
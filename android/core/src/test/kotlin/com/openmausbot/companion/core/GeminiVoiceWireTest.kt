package com.openmausbot.companion.core

import java.time.Instant
import kotlin.test.*
import kotlinx.serialization.json.*

class GeminiVoiceWireTest {
    private val now = Instant.parse("2026-11-20T00:00:00Z")
    private val endpoint = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContentConstrained"
    private fun grant(url: String = endpoint, expires: String = "2026-11-20T00:01:00Z") =
        GeminiLiveGrant("synthetic-session", "auth_tokens/test", url, "models/gemini-3.8-live", expires)
    @Test fun grantOnlyForGoogleAndNotExpired() {
        assertEquals(endpoint, grant().socketUrl(now))
        assertFalse(grant().socketUrl(now).contains("auth_tokens"))
        assertFails { grant("wss://example.org/ws").socketUrl(now) }
        assertFails { grant(endpoint + "?existing=1").socketUrl(now) }
        assertFails { grant(expires = "2026-11-19T23:59:59Z").socketUrl(now) }
        assertFalse(grant().toString().contains("auth_tokens"))
    }
    @Test fun setupDoesNotOverrideServerPolicy() {
        val setup = GeminiVoiceWire.setup("models/gemini-3.8-live")["setup"]!!.jsonObject
        assertEquals(setOf("model", "sessionResumption"), setup.keys)
        assertEquals("resume", GeminiVoiceWire.setup("models/gemini-3.8-live", "resume")["setup"]!!.jsonObject["sessionResumption"]!!.jsonObject["handle"]!!.jsonPrimitive.content)
    }
    @Test fun pcmUsesBoundedFormat() {
        val data = GeminiVoiceWire.microphone(byteArrayOf(0, 1, 2, 3))["realtimeInput"]!!.jsonObject["audio"]!!.jsonObject
        assertEquals("audio/pcm;rate=16000", data["mimeType"]!!.jsonPrimitive.content)
        assertEquals("AAECAw==", data["data"]!!.jsonPrimitive.content)
        assertFails { GeminiVoiceWire.microphone(byteArrayOf(1)) }
        assertFails { GeminiVoiceWire.microphone(ByteArray(32002)) }
    }
    @Test fun parsingAllowsOnlyDelegateAndRespectsCancellation() {
        val f = GeminiVoiceWire.parse("""{"setupComplete":{},"serverContent":{"inputTranscription":{"text":"test"},"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AAEC/w=="}}]}},"toolCall":{"functionCalls":[{"name":"delegate","id":"ok"},{"name":"post_voucher","id":"bad"},{"name":"delegate","id":"cancel"}]},"toolCallCancellation":{"ids":["cancel"]}}""")!!
        assertTrue(f.connected)
        assertEquals("test", f.heard)
        assertContentEquals(byteArrayOf(0,1,2,-1), f.pcm.single())
        assertEquals(listOf("ok"), f.delegateIds)
        assertEquals(listOf("cancel"), f.cancelledIds)
        assertNull(GeminiVoiceWire.parse("not json"))
    }
    @Test fun delegateResponseUsesFixedToolName() {
        val response = GeminiVoiceWire.delegateAnswer("call1", "verified")["toolResponse"]!!.jsonObject["functionResponses"]!!.jsonArray.single().jsonObject
        assertEquals("delegate", response["name"]!!.jsonPrimitive.content)
        assertEquals("verified", response["response"]!!.jsonObject["result"]!!.jsonPrimitive.content)
    }
}

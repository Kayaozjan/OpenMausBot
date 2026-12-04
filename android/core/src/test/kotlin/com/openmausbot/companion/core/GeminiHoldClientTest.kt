package com.openmausbot.companion.core

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.Test
import kotlin.test.assertEquals

class GeminiHoldClientTest {
    @Test
    fun releaseEndsAnAudioTurnNotItsPairedSession() = runBlocking {
        MockWebServer().use { server ->
            val route = "/api/companion/gemini-live/relay"
            val id = "01234567-89ab-cdef-0123-456789abcdef"
            server.enqueue(MockResponse().setHeader("content-type", "application/json")
                .setBody("""{"session_id":"$id"}"""))
            repeat(5) { server.enqueue(MockResponse().setResponseCode(200)) }
            server.start()
            val connection = requireNotNull(Connection.parse(server.url("/").toString()))
            val live = CompanionClient(connection, "paired-token").openGeminiRelay(false)
            live.sendAudio(byteArrayOf(1, 0, 2, 0))
            live.releaseAudio()
            live.sendAudio(byteArrayOf(3, 0))
            live.releaseAudio()
            live.close()

            assertEquals(route, server.takeRequest().path)
            for ((action, size) in listOf("audio" to 4L, "release" to 0L,
                "audio" to 2L, "release" to 0L, "end" to 0L)) {
                val request = server.takeRequest()
                assertEquals("POST", request.method)
                assertEquals("$route/$id/$action", request.path)
                assertEquals(size, request.bodySize)
                assertEquals("Bearer paired-token", request.getHeader("Authorization"))
            }
        }
    }
}

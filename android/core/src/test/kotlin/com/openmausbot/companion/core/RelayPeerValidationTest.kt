package com.openmausbot.companion.core

import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import kotlin.test.*
import kotlinx.serialization.json.*

/** Local-only negative tests: neither a redirect nor an unexpected protocol
 * may receive a relay admission frame. Uses only checked-in public test vectors. */
class RelayPeerValidationTest {
    private val vector = CompanionJson.parseToJsonElement(
        javaClass.getResource("/relay-v1.json")!!.readText()
    ).jsonObject
    private val descriptor = (RelayPairingPolicy.parse(
        vector["V7"]!!.jsonObject["valid"]!!.jsonArray.first {
            it.jsonObject["name"]!!.jsonPrimitive.content == "relay"
        }.jsonObject["value"]!!.jsonPrimitive.content
    ) as RelayPairingPolicy.Parsed.Valid).descriptor
    private fun server() = MockWebServer().apply {
        start(InetAddress.getByName("127.0.0.1"),0)
    }
    private fun url(s:MockWebServer) = s.url("/v1/phone").toString().replaceFirst("http:","ws:")
    private fun client() = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()

    @Test fun relayRedirectIsNotFollowed() {
        server().use { relay -> server().use { other ->
            relay.enqueue(MockResponse().setResponseCode(302).setHeader("Location",other.url("/v1/phone")))
            other.enqueue(MockResponse().setResponseCode(403))
            RelayChannel(descriptor,"synthetic-fixture",client(),url(relay),false).use {
                assertFailsWith<java.io.IOException> { it.dial(3000) }
            }
            assertEquals(1,relay.requestCount)
            assertEquals(0,other.requestCount)
        } }
    }

    @Test fun missingSubprotocolNeverReceivesAdmission() {
        val frames=AtomicInteger()
        server().use { relay ->
            relay.enqueue(MockResponse().withWebSocketUpgrade(object:WebSocketListener(){
                override fun onMessage(webSocket: WebSocket, text:String) { frames.incrementAndGet() }
                override fun onMessage(webSocket: WebSocket, bytes:ByteString) { frames.incrementAndGet() }
                override fun onClosing(webSocket:WebSocket,code:Int,reason:String) {
                    webSocket.close(1000,"")
                }
            }))
            RelayChannel(descriptor,"synthetic-fixture",client(),url(relay),false).use {
                assertFailsWith<RelayAuthFailure>{it.dial(3000)}
            }
            assertEquals(0,frames.get())
        }
    }
}

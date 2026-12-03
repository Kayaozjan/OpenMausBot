package com.openmausbot.companion.core

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.TimeUnit

/** One authorized provider session. No ERP actions or long-lived credentials. */
class GeminiLiveTransport(private val onFrame: (GeminiVoiceWire.Frame) -> Unit, private val onEnded: () -> Unit, private val onFailureCode: (String) -> Unit = {}) : AutoCloseable {
    private val gate = GeminiLiveStreamGate()
    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS).pingInterval(20, TimeUnit.SECONDS).build()
    private var socket: WebSocket? = null
    private var started = false
    private var ended = false

    @Synchronized fun start(grant: GeminiLiveGrant, resumeHandle: String? = null) {
        check(!started && !ended) { "Voice transport already used" }
        val request = Request.Builder().url(grant.socketUrl())
            .header("Authorization", "Token " + grant.token).build()
        val setup = GeminiVoiceWire.setup(grant.model, resumeHandle).toString()
        started = true
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(this@GeminiLiveTransport) {
                    if (ended || !webSocket.send(setup)) finish()
                }
            }
            override fun onMessage(webSocket: WebSocket, text: String) { receive(text) }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (bytes.size > 2_000_000) finish() else receive(bytes.utf8())
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { onFailureCode("WS-CLOSE-" + code); finish() }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { finish() }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                onFailureCode(response?.let { "HTTP-" + it.code } ?: when (t) {
                    is java.net.UnknownHostException -> "DNS"
                    is javax.net.ssl.SSLException -> "TLS"
                    is java.net.SocketTimeoutException -> "TIMEOUT"
                    is java.net.ConnectException -> "CONNECT"
                    else -> "PROVIDER-IO"
                })
                finish()
            }
        })
    }

    @Synchronized private fun receive(text: String) {
        if (ended) return
        val frame = GeminiVoiceWire.parse(text) ?: return
        val accepted = gate.receive(frame) ?: return
        try { onFrame(accepted) } catch (_: Exception) { finish(); return }
        if (accepted.goAway) finish()
    }

    @Synchronized fun microphone(pcm: ByteArray): Boolean {
        if (ended) return false
        val payload = gate.microphone(pcm) ?: return false
        val ws = socket ?: return false
        if (ws.queueSize() > 262_144 || !ws.send(payload)) {
            finish()
            return false
        }
        return true
    }

    @Synchronized private fun finish() {
        if (ended) return
        ended = true
        gate.close()
        socket?.cancel()
        socket = null
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
        onEnded()
    }

    override fun close() { finish() }
}
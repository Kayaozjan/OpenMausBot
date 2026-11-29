package com.openmausbot.companion.core

import kotlinx.serialization.json.*

/** One writer sends batches; unsuccessful requests retry the identical sequence and contents. */
class GeminiRelayOutbox(private val sessionId: String, private val relayToken: String) {
    init {
        require(sessionId.isNotBlank() && sessionId.length <= 200)
        require(relayToken.isNotBlank() && relayToken.length <= 1024)
    }
    class Batch internal constructor(val from: Long, val count: Int, val body: JsonObject) {
        override fun toString() = "VoiceRelayBatch(from=$from,count=$count,body=redacted)"
    }
    private val events = ArrayDeque<JsonObject>()
    private var nextSequence = 0L
    private var inFlight: Batch? = null
    private var connected = false
    private var terminal = false
    private var hasSpeech = false
    private val delegated = HashSet<String>()

    @Synchronized fun connected() {
        check(!connected && !terminal)
        add(buildJsonObject { put("type", "connected") })
        connected = true
    }

    @Synchronized fun heard(text: String, startMs: Long, endMs: Long) {
        check(connected && !terminal)
        require(startMs >= 0 && endMs >= startMs)
        val heard = text.trim().take(2000)
        if (heard.isEmpty()) return
        add(buildJsonObject {
            put("type", "heard"); put("text", heard); put("startMs", startMs); put("endMs", endMs)
        })
        hasSpeech = true
    }

    @Synchronized fun delegate(id: String, atMs: Long): Boolean {
        check(connected && !terminal)
        require(Regex("[A-Za-z0-9_.:-]{1,120}").matches(id) && atMs >= 0)
        // Only the person's finalized transcript is relayed as the request, never model tool args.
        if (!hasSpeech || id in delegated || delegated.size >= 1000) return false
        add(buildJsonObject { put("type", "delegate"); put("id", id); put("atMs", atMs) })
        delegated.add(id)
        hasSpeech = false
        return true
    }

    @Synchronized fun spoke(startMs: Long, endMs: Long) {
        check(connected && !terminal)
        require(startMs >= 0 && endMs >= startMs)
        add(buildJsonObject { put("type", "spoke"); put("startMs", startMs); put("endMs", endMs) })
    }

    @Synchronized fun ended(reason: String) {
        if (terminal) return
        require(Regex("[a-z_]{0,40}").matches(reason))
        add(buildJsonObject { put("type", "ended"); put("reason", reason) })
        terminal = true
    }

    @Synchronized fun batch(): Batch? {
        inFlight?.let { return it }
        if (events.isEmpty()) return null
        val selected = events.take(20)
        return Batch(nextSequence, selected.size, request {
            put("from", nextSequence)
            put("events", JsonArray(selected))
        }).also { inFlight = it }
    }

    @Synchronized fun acknowledge(batch: Batch) {
        check(inFlight === batch) { "Unknown or stale relay acknowledgement" }
        repeat(batch.count) { events.removeFirst() }
        nextSequence += batch.count
        inFlight = null
    }

    fun pollBody(): JsonObject = request { put("wait", true) }

    private fun add(event: JsonObject) {
        check(events.size < 200) { "Voice relay queue full" }
        events.addLast(event)
    }
    private fun request(fields: JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject {
        put("sessionId", sessionId)
        put("token", relayToken)
        fields()
    }
    override fun toString() = "GeminiRelayOutbox(redacted)"
}

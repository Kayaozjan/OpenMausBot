package com.openmausbot.companion.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

@Serializable
internal data class GeminiRelayGrant(@SerialName("session_id") val id: String)

class GeminiRelayFailure(val code: String) : Exception()

class GeminiRelaySession internal constructor(
    val events: Flow<GeminiRelayEvent>,
    val sendAudio: suspend (ByteArray) -> Unit,
    val releaseAudio: suspend () -> Unit,
    val close: suspend () -> Unit,
    val confirmCalculation: suspend (String) -> String,
)

@Serializable
data class GeminiCalculation(val challenge: String, val op: String, val left: Long, val right: Long) {
    val expression: String get() = left.toString() + (when (op) { "ADD" -> " + "; "SUB" -> " − "; "MUL" -> " × "; else -> " ? " }) + right
}

@Serializable
internal data class GeminiCalculationResult(val result: String)

data class GeminiRelayEvent(val frame: GeminiVoiceWire.Frame? = null, val calculation: GeminiCalculation? = null, val cancelled: Boolean = false)

internal fun relayVoiceEvents(request: Request, client: OkHttpClient): Flow<GeminiRelayEvent> = callbackFlow {
    val call = client.newCall(request)
    val reader = launch(Dispatchers.IO) {
        try {
            call.execute().use { r ->
                if (!r.isSuccessful) throw GeminiRelayFailure("RELAY-HTTP-" + r.code)
                val src = r.body?.source() ?: throw GeminiRelayFailure("RELAY-STREAM")
                val gate = GeminiLiveStreamGate()
                while (isActive && !src.exhausted()) {
                    val line = src.readUtf8LineStrict(530_000)
                    if (!line.startsWith("data: ")) continue
                    val payload = line.substring(6)
                    val value = CompanionJson.parseToJsonElement(payload) as? JsonObject ?: continue
                    if (value["relayCalculationCancelled"]?.toString() == "true") {
                        send(GeminiRelayEvent(cancelled = true))
                        continue
                    }
                    val proposal = value["relayCalculation"]
                    if (proposal != null) {
                        val calc = CompanionJson.decodeFromString(GeminiCalculation.serializer(), proposal.toString())
                        require(Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}").matches(calc.challenge))
                        require(calc.op in setOf("ADD", "SUB", "MUL") && calc.left in -100_000_000L..100_000_000L && calc.right in -100_000_000L..100_000_000L)
                        send(GeminiRelayEvent(calculation = calc))
                        continue
                    }
                    val failure = (value["relayError"] as? JsonPrimitive)?.content
                    if (failure != null) {
                        if (failure == "SESSION-ENDED") break
                        throw GeminiRelayFailure(failure.takeIf { Regex("[A-Z-]{1,32}").matches(it) } ?: "RELAY-STREAM")
                    }
                    val result = GeminiVoiceWire.parse(payload)?.let(gate::receive) ?: continue
                    send(GeminiRelayEvent(frame = result))
                }
                gate.close()
            }
            close()
        } catch (_: CancellationException) {
        } catch (e: GeminiRelayFailure) {
            close(e)
        } catch (_: Exception) {
            close(GeminiRelayFailure("RELAY-IO"))
        }
    }
    awaitClose { call.cancel(); reader.cancel() }
}
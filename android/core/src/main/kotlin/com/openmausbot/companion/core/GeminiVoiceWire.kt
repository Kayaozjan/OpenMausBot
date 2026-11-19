package com.openmausbot.companion.core

import java.net.URI
import java.time.Instant
import java.util.Base64
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

/** Short-lived credentials issued by the paired harness, never the provider API key. */
@Serializable
class GeminiLiveGrant(
    @SerialName("session_id") val sessionId: String,
    val token: String,
    @SerialName("ws_url") val wsUrl: String,
    val model: String,
    @SerialName("expires_at") val expiresAt: String,
) {
    fun socketUrl(now: Instant = Instant.now()): String {
        require(Regex("auth_tokens/[A-Za-z0-9_.-]{1,512}").matches(token)) { "Invalid voice grant" }
        require(Regex("models/[A-Za-z0-9_.-]{1,80}").matches(model)) { "Invalid voice model" }
        require(runCatching { Instant.parse(expiresAt).isAfter(now) }.getOrDefault(false)) { "Voice grant expired" }
        require(runCatching {
            val u = URI(wsUrl)
            u.scheme == "wss" && u.host == "generativelanguage.googleapis.com" &&
                u.port in listOf(-1, 443) && u.userInfo == null && u.rawQuery == null &&
                u.fragment == null &&
                u.rawPath == "/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContentConstrained"
        }.getOrDefault(false)) { "Unsupported voice endpoint" }
        return wsUrl + "?access_token=" + token.replace("/", "%2F")
    }
    override fun toString() = "GeminiLiveGrant(redacted)"
}

object GeminiVoiceWire {
    fun setup(model: String, resumeHandle: String? = null): JsonObject {
        require(Regex("models/[A-Za-z0-9_.-]{1,80}").matches(model))
        return buildJsonObject {
            putJsonObject("setup") {
                put("model", model)
                putJsonObject("sessionResumption") {
                    if (resumeHandle != null) put("handle", resumeHandle)
                }
            }
        }
    }

    /** One bounded, signed 16-bit PCM chunk at 16 kHz, little-endian. */
    fun microphone(pcm: ByteArray): JsonObject {
        require(pcm.isNotEmpty() && pcm.size <= 32_000 && pcm.size % 2 == 0)
        return buildJsonObject {
            putJsonObject("realtimeInput") {
                putJsonObject("audio") {
                    put("mimeType", "audio/pcm;rate=16000")
                    put("data", Base64.getEncoder().encodeToString(pcm))
                }
            }
        }
    }

    fun audioEnd(): JsonObject = buildJsonObject {
        putJsonObject("realtimeInput") { put("audioStreamEnd", true) }
    }

    fun delegateAnswer(id: String, verifiedResult: String): JsonObject {
        require(Regex("[A-Za-z0-9_.:-]{1,120}").matches(id))
        require(verifiedResult.length <= 16_000)
        return buildJsonObject {
            putJsonObject("toolResponse") {
                putJsonArray("functionResponses") {
                    add(buildJsonObject {
                        put("id", id)
                        put("name", "delegate")
                        putJsonObject("response") {
                            put("result", verifiedResult)
                            put("scheduling", "WHEN_IDLE")
                        }
                    })
                }
            }
        }
    }

    data class Frame(
        val connected: Boolean = false,
        val heard: String? = null,
        val said: String? = null,
        val pcm: List<ByteArray> = emptyList(),
        val delegateIds: List<String> = emptyList(),
        val cancelledIds: List<String> = emptyList(),
        val interrupted: Boolean = false,
        val turnComplete: Boolean = false,
        val resumeHandle: String? = null,
        val goAway: Boolean = false,
    )

    fun parse(raw: String): Frame? = runCatching {
        require(raw.length <= 2_000_000)
        val envelope = CompanionJson.parseToJsonElement(raw).jsonObject
        val content = envelope["serverContent"] as? JsonObject
        val audio = ((content?.get("modelTurn") as? JsonObject)?.get("parts") as? JsonArray)
            .orEmpty().mapNotNull { part ->
                val inline = (part as? JsonObject)?.get("inlineData") as? JsonObject ?: return@mapNotNull null
                val mime = inline.string("mimeType") ?: return@mapNotNull null
                if (mime != "audio/pcm;rate=24000" && mime != "audio/pcm") return@mapNotNull null
                val data = inline.string("data") ?: return@mapNotNull null
                Base64.getDecoder().decode(data).takeIf { it.isNotEmpty() && it.size % 2 == 0 && it.size <= 1_000_000 }
            }
        val calls = ((envelope["toolCall"] as? JsonObject)?.get("functionCalls") as? JsonArray)
            .orEmpty().mapNotNull { part ->
                val call = part as? JsonObject ?: return@mapNotNull null
                if (call.string("name") != "delegate") return@mapNotNull null
                call.string("id")?.takeIf { Regex("[A-Za-z0-9_.:-]{1,120}").matches(it) }
            }.distinct()
        val cancelled = ((envelope["toolCallCancellation"] as? JsonObject)?.get("ids") as? JsonArray)
            .orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.distinct()
        val resume = envelope["sessionResumptionUpdate"] as? JsonObject
        Frame(
            connected = envelope.containsKey("setupComplete"),
            heard = (content?.get("inputTranscription") as? JsonObject)?.string("text"),
            said = (content?.get("outputTranscription") as? JsonObject)?.string("text"),
            pcm = audio,
            delegateIds = calls.filterNot { it in cancelled },
            cancelledIds = cancelled,
            interrupted = content?.flag("interrupted") == true,
            turnComplete = content?.flag("turnComplete") == true,
            resumeHandle = resume?.takeIf { it.flag("resumable") }?.string("newHandle"),
            goAway = envelope.containsKey("goAway"),
        )
    }.getOrNull()

    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    private fun JsonObject.flag(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull == true
}

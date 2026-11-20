package com.openmausbot.companion.core

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import kotlinx.serialization.json.*

/**
 * Independent Techochef relay pairing policy. Pure public metadata: no access to
 * saved sessions, device secrets, clipboard, network, or existing paired app.
 * A future UI may render the result; authenticated transport is a separate boundary.
 */
@ConsistentCopyVisibility
data class RelayIdentityCard internal constructor(
    val fingerprint: String,
    val relayNodes: List<String>,
    val remoteAllowed: Boolean,
)

sealed interface RelayReview {
    data class Confirm(val identity: RelayIdentityCard) : RelayReview
    data object UpdateRequired : RelayReview
    data object Invalid : RelayReview
    data object LocalOnly : RelayReview
    data object RelayNotAvailable : RelayReview
    data object IdentityChanged : RelayReview
}

object RelayPairingPolicy {
    internal sealed interface Parsed {
        data class Valid(val descriptor: RelayDescriptor) : Parsed
        data object Update : Parsed
        data object Reject : Parsed
    }

    internal fun parse(encoded: String): Parsed {
        if (encoded.length !in 1..1024) return Parsed.Reject
        return try {
            val bytes = RelayCrypto.unb64(encoded)
            val raw = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
            val obj = CompanionJson.parseToJsonElement(raw) as? JsonObject ?: return Parsed.Reject
            parse(obj)
        } catch (_: Exception) { Parsed.Reject }
    }

    internal fun parse(obj: JsonObject): Parsed {
        val version = obj["v"] as? JsonPrimitive ?: return Parsed.Reject
        val n = version.takeUnless { it.isString }?.intOrNull ?: return Parsed.Reject
        if (n > 1) return Parsed.Update
        if (n != 1) return Parsed.Reject
        fun string(name: String): String? = (obj[name] as? JsonPrimitive)
            ?.takeIf { it.isString }?.content
        val key = string("k") ?: return Parsed.Reject
        val hasHost = "h" in obj
        val hasNodes = "r" in obj
        if (hasHost != hasNodes) return Parsed.Reject
        val routes = if ("routes" in obj) string("routes") ?: return Parsed.Reject else null
        val host = if (hasHost) string("h") ?: return Parsed.Reject else null
        val nodes = if (hasNodes) {
            val list = obj["r"] as? JsonArray ?: return Parsed.Reject
            if (list.size !in 1..4) return Parsed.Reject
            list.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: return Parsed.Reject }
        } else null
        return try {
            Parsed.Valid(RelayDescriptor(n, key, host, nodes, routes).validated())
        } catch (_: Exception) { Parsed.Reject }
    }

    /** Public-key fingerprint is display-only; full key, not its abbreviation, is pinned. */
    private fun card(d: RelayDescriptor): RelayIdentityCard {
        val fingerprint = RelayCrypto.sha(RelayCrypto.unb64(d.k))
            .joinToString("") { "%02X".format(it.toInt() and 255) }.chunked(4).joinToString(" ")
        return RelayIdentityCard(fingerprint, d.r.orEmpty().toList(), d.routes != "local")
    }
    private fun result(parsed: Parsed): RelayReview = when (parsed) {
        Parsed.Update -> RelayReview.UpdateRequired
        Parsed.Reject -> RelayReview.Invalid
        is Parsed.Valid -> when {
            parsed.descriptor.routes == "local" -> RelayReview.LocalOnly
            parsed.descriptor.h == null -> RelayReview.RelayNotAvailable
            else -> RelayReview.Confirm(card(parsed.descriptor))
        }
    }

    /** Review only, not consent or a successful connection. No plaintext fallback. */
    fun review(encoded: String): RelayReview = result(parse(encoded))

    /**
     * For use only after an authenticated response. Reject key or host identity
     * changes; keep the original pin and require an explicit new pairing.
     * This function does not perform authentication or change persistent storage.
     */
    fun reviewAuthenticatedUpdate(pinned: String, response: JsonObject): RelayReview {
        val prior = (parse(pinned) as? Parsed.Valid)?.descriptor ?: return RelayReview.Invalid
        val update = parse(response)
        if (update !is Parsed.Valid) return result(update)
        val next = update.descriptor
        if (!MessageDigest.isEqual(RelayCrypto.unb64(prior.k), RelayCrypto.unb64(next.k)))
            return RelayReview.IdentityChanged
        if (prior.h != null && next.h != null &&
            !MessageDigest.isEqual(RelayCrypto.unb64(prior.h), RelayCrypto.unb64(next.h)))
            return RelayReview.IdentityChanged
        return result(update)
    }
}

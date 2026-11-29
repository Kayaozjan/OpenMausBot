package com.openmausbot.companion.core

import java.net.URI
import kotlinx.serialization.Serializable

@Serializable
data class TechochefRelease(
    val packageId: String,
    val channel: String,
    val versionCode: Long,
    val versionName: String,
    val url: String,
    val sha256: String? = null,
)

@Serializable
data class TechochefReleaseEnvelope(val release: TechochefRelease? = null)

/** A notification, not an installer. Android/Play checks signing identity on upgrade. */
object TechochefUpdatePolicy {
    fun channel(packageId: String): String = if (packageId.endsWith(".preview")) "preview" else "stable"

    fun accept(offer: TechochefRelease?, packageId: String, installed: Long): TechochefRelease? {
        val release = offer ?: return null
        if (release.packageId != packageId || release.channel != channel(packageId) ||
            release.versionCode <= installed || release.versionCode > Int.MAX_VALUE ||
            !release.versionName.matches(Regex("[0-9A-Za-z][0-9A-Za-z.+-]{0,79}"))) return null
        if (release.url.length > 512) return null
        val uri = runCatching { URI(release.url) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.rawUserInfo != null || uri.port != -1 || uri.rawFragment != null) return null
        return when (release.channel) {
            "preview" -> release.takeIf {
                uri.host == "github.com" && uri.rawQuery == null &&
                    uri.rawPath.matches(Regex("/ghsmohamad-tech/techochef-voice-preview/releases/tag/[A-Za-z0-9._-]+")) &&
                    release.sha256?.matches(Regex("[A-Fa-f0-9]{64}")) == true
            }
            "stable" -> release.takeIf {
                uri.host == "play.google.com" && uri.rawPath == "/store/apps/details" &&
                    uri.rawQuery == "id=$packageId"
            }
            else -> null
        }
    }
}

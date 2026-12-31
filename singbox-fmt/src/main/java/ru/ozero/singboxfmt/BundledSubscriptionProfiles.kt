package ru.ozero.singboxfmt

import java.security.MessageDigest
import java.nio.charset.CharacterCodingException
import ru.ozero.singboxfmt.BuiltinSubscriptionIdentity.Preset

/** The release catalogue is part of the application, never derived from the supplied payload. */
class BundledSubscriptionProfiles(trusted: Map<Preset, Release>, supplied: Map<Preset, Payload>) {
    data class Release(val version: Long, val sizeBytes: Int, val sha256: String)

    class Payload(private val version: Long, bytes: ByteArray) {
        private val content = bytes.copyOf()

        internal fun verifiedBody(release: Release): String? {
            if (version != release.version || content.size != release.sizeBytes) return null
            val checksum = MessageDigest.getInstance("SHA-256").digest(content)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            if (checksum != release.sha256) return null
            return try {
                content.decodeToString(throwOnInvalidSequence = true).takeIf { it.isNotBlank() }
            } catch (_: CharacterCodingException) {
                null
            }
        }
    }

    private val releases = trusted.toMap()
    private val payloads = supplied.toMap()

    fun body(provider: String, id: String, url: String): String? {
        if (releases.isEmpty()) return null
        val source = BuiltinSubscriptionIdentity.find(url, releases.keys.toList()) ?: return null
        if (source.provider != provider || source.id != id || source.url != url) return null
        return payloads[source]?.verifiedBody(releases.getValue(source))
    }

    companion object {
        val bundled = BundledSubscriptionProfiles(emptyMap(), emptyMap())
    }
}

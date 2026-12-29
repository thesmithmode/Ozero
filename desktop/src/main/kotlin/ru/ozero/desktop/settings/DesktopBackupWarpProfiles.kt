package ru.ozero.desktop.settings

import java.io.IOException
import java.util.UUID
import org.json.JSONObject
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.engines.warp.UnsupportedDesktopWarpPeerException

internal object DesktopBackupWarpProfiles {
    private val PROFILE_FIELDS = setOf("id", "name", "config")

    fun decode(
        root: JSONObject,
        hasMetadata: Boolean,
        maxProfiles: Int,
        maxProfileBytes: Int,
    ): List<DesktopWarpProfileSlot> {
        val profileArray = root.optJSONArray("warpProfiles")
            ?: throw IOException("Backup WARP profile list is invalid")
        if (profileArray.length() > maxProfiles) throw IOException("Backup has too many WARP profiles")
        val ids = mutableSetOf<String>()
        return buildList {
            for (index in 0 until profileArray.length()) {
                val item = profileArray.optJSONObject(index) ?: throw IOException("Backup WARP profile is invalid")
                add(decodeProfile(item, hasMetadata, ids, maxProfileBytes))
            }
        }
    }

    private fun decodeProfile(
        item: JSONObject,
        hasMetadata: Boolean,
        ids: MutableSet<String>,
        maxProfileBytes: Int,
    ): DesktopWarpProfileSlot {
        validateProfileFields(item, hasMetadata, ids, maxProfileBytes)
        val id = item.optString("id")
        val name = item.optString("name")
        val profile = parseProfile(item.optString("config"))
        val restored = if (hasMetadata) {
            val metadata = item.optJSONObject("metadata") ?: throw IOException("Invalid WARP profile metadata")
            DesktopWarpProfileMetadata.apply(profile, metadata)
        } else {
            profile
        }
        return DesktopWarpProfileSlot(id = id, name = name, profile = restored)
    }

    private fun validateProfileFields(
        item: JSONObject,
        hasMetadata: Boolean,
        ids: MutableSet<String>,
        maxProfileBytes: Int,
    ) {
        val expectedFields = if (hasMetadata) PROFILE_FIELDS + "metadata" else PROFILE_FIELDS
        if (item.keys().asSequence().toSet() != expectedFields) {
            throw IOException("Backup WARP profile format is not supported")
        }
        val id = item.optString("id")
        val name = item.optString("name")
        val config = item.optString("config")
        if (item.opt("id") !is String || item.opt("name") !is String || item.opt("config") !is String) {
            invalidProfile()
        }
        if (!isUuid(id) || !ids.add(id)) {
            invalidProfile()
        }
        if (!isSafeDesktopWarpProfileName(name) ||
            config.toByteArray(Charsets.UTF_8).size > maxProfileBytes
        ) {
            invalidProfile()
        }
    }

    private fun invalidProfile(): Nothing = throw IOException("Backup WARP profile is invalid")

    private fun parseProfile(config: String): DesktopWarpProfile =
        when (val result = DesktopWarpProfile.parse(config)) {
            is DesktopWarpProfileResult.Parsed -> result.profile
            DesktopWarpProfileResult.UnsupportedPeerConfiguration -> throw UnsupportedDesktopWarpPeerException()
            DesktopWarpProfileResult.InvalidProfile,
            DesktopWarpProfileResult.TooLarge -> throw IOException("Backup WARP profile is invalid")
        }

    private fun isUuid(value: String): Boolean = runCatching {
        UUID.fromString(value).toString() == value
    }.getOrDefault(false)
}

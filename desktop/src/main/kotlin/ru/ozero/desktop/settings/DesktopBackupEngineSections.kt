package ru.ozero.desktop.settings

import java.io.IOException
import org.json.JSONObject
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.engines.masque.MasqueProfile
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.vpn.routing.DesktopRoutingConfigJson
import ru.ozero.shared.routingui.RoutingConfig

internal object DesktopBackupEngineSections {
    private val MASQUE_FIELDS = setOf("profileJson", "transport")

    fun decodeSingboxProfile(value: Any?, maxBytes: Int): String? = when (value) {
        JSONObject.NULL -> null
        is String -> {
            if (value.toByteArray(Charsets.UTF_8).size > maxBytes) {
                throw IOException("Backup sing-box profile exceeds the size limit")
            }
            try {
                SingboxDesktopProfile.parse(value)
            } catch (_: IllegalArgumentException) {
                throw IOException("Backup sing-box profile is invalid")
            }
            value
        }
        else -> throw IOException("Backup sing-box profile is invalid")
    }

    fun decodeMasqueProfile(root: JSONObject, present: Boolean): JSONObject? {
        if (!present) return null
        return when (val value = root.opt("masqueProfile")) {
            JSONObject.NULL -> null
            is JSONObject -> {
                if (value.keys().asSequence().toSet() != MASQUE_FIELDS ||
                    value.opt("profileJson") !is String ||
                    value.opt("transport") !is String
                ) {
                    throw IOException("Backup MASQUE profile is invalid")
                }
                try {
                    MasqueProfile.parse(value.getString("profileJson"))
                    MasqueTransport.valueOf(value.getString("transport"))
                } catch (failure: Exception) {
                    DesktopApplicationExceptionLogging.recordCaught(
                        "Backup",
                        "Validate MASQUE backup profile",
                        failure,
                    )
                    throw IOException("Backup MASQUE profile is invalid")
                }
                value
            }
            else -> throw IOException("Backup MASQUE profile is invalid")
        }
    }

    fun decodeGfVpn(
        root: JSONObject,
        version: Int,
        gfVersion: Int,
        categories: Set<BackupCategory>,
    ): GfVpnV2Settings? {
        if (version < gfVersion) return null
        if (BackupCategory.GFVPN !in categories &&
            (version == gfVersion || root.opt("gfVpn") != JSONObject.NULL)
        ) {
            throw IOException("Missing gfVPN category")
        }
        return when (val item = root.opt("gfVpn")) {
            JSONObject.NULL -> null
            is JSONObject -> DesktopGfVpnSettingsStore.decodeBackup(item)
            else -> throw IOException("Invalid gfVPN archive section")
        }
    }

    fun decodeRouting(
        root: JSONObject,
        version: Int,
        routingVersion: Int,
        gfVersion: Int,
        categories: Set<BackupCategory>,
    ): RoutingConfig? {
        if (version == routingVersion || version >= gfVersion && !root.isNull("routingPolicy")) {
            if (BackupCategory.CORE !in categories) throw IOException("Routing must belong to core settings")
            val value = root.optJSONObject("routingPolicy") ?: throw IOException("Backup routing policy is invalid")
            return DesktopRoutingConfigJson.fromJson(value.toString())
        }
        return null
    }
}

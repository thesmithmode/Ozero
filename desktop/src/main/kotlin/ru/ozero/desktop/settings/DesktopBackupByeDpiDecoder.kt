package ru.ozero.desktop.settings

import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import java.io.IOException

internal object DesktopBackupByeDpiDecoder {
    data class Section(val settings: DesktopByeDpiSettings, val hasSavedStrategies: Boolean)

    fun decodeSection(root: JSONObject, version: Int): Section {
        val value = root.optJSONObject("byeDpiSettings")
        val hasSavedStrategies = version == SAVED_BYEDPI_VERSION ||
            (version >= WARP_METADATA_VERSION && value?.has("savedStrategies") == true)
        val hasUiState = version == BYEDPI_UI_VERSION ||
            (version >= WARP_TRANSPORT_CHOICE_VERSION && value?.has("useUiMode") == true)
        val hasDns = version == BYEDPI_DNS_VERSION ||
            (version >= SINGBOX_POLICY_VERSION && value?.has("dnsServers") == true)
        if (hasUiState && !hasSavedStrategies) invalidBackup()
        val settings = if (version < BYEDPI_FORMAT_VERSION) {
            DesktopByeDpiSettings()
        } else {
            decode(value ?: invalidBackup(), hasSavedStrategies, hasUiState, hasDns)
        }
        return Section(settings, hasSavedStrategies)
    }

    fun decode(
        value: JSONObject,
        savedLibrary: Boolean,
        uiFormat: Boolean,
        dnsFormat: Boolean,
    ): DesktopByeDpiSettings {
        validateFields(value, savedLibrary, uiFormat, dnsFormat)
        val hostsJson = value.getJSONArray("hosts")
        val hosts = (0 until hostsJson.length()).map { index ->
            hostsJson.opt(index) as? String ?: invalidBackup()
        }
        return try {
            DesktopByeDpiSettings(
                args = value.getString("args"),
                hostsMode = DesktopByeDpiHostsMode.valueOf(value.getString("hostsMode")),
                dnsServers = if (dnsFormat) DesktopByeDpiSettings.decodeDnsServers(value) else emptyList(),
                hosts = hosts,
                savedStrategies = decodeSavedStrategies(value, savedLibrary, uiFormat),
                useUiMode = if (uiFormat) {
                    requireNotNull(value.get("useUiMode") as? Boolean) { "Invalid ByeDPI UI mode" }
                } else {
                    false
                },
                uiSettings = decodeUiSettings(value, uiFormat),
            ).also { it.portableJson() }
        } catch (_: Exception) {
            throw IOException("Backup ByeDPI settings are invalid")
        }
    }

    private fun decodeSavedStrategies(
        value: JSONObject,
        savedLibrary: Boolean,
        uiFormat: Boolean,
    ): List<DesktopSavedByeDpiStrategy> = if (savedLibrary) {
        DesktopSavedByeDpiStrategies.decode(value.getJSONArray("savedStrategies")).also {
            require(uiFormat || it.isNotEmpty())
        }
    } else {
        emptyList()
    }

    private fun decodeUiSettings(value: JSONObject, uiFormat: Boolean): ByeDpiUiSettings = if (uiFormat) {
        val json = value.getJSONObject("uiSettings")
        ByeDpiUiSettings.fromJson(json.toString()).also {
            require(json.similar(JSONObject(it.toJson())))
        }
    } else {
        ByeDpiUiSettings.DEFAULT
    }

    private fun validateFields(value: JSONObject, savedLibrary: Boolean, uiFormat: Boolean, dnsFormat: Boolean) {
        if (dnsFormat && !uiFormat) invalidBackup()
        val fields =
            setOf("args", "hostsMode", "hosts") + (if (savedLibrary) setOf("savedStrategies") else emptySet()) +
                (if (uiFormat) setOf("useUiMode", "uiSettings") else emptySet()) +
                (if (dnsFormat) setOf("dnsServers") else emptySet())
        val validTypes =
            value.opt("args") is String && value.opt("hostsMode") is String && value.opt("hosts") is JSONArray
        if (value.keys().asSequence().toSet() != fields || !validTypes) invalidBackup()
    }

    private fun invalidBackup(): Nothing = throw IOException("Backup ByeDPI settings are invalid")
}

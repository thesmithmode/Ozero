package ru.ozero.corebackup

import org.json.JSONObject
import ru.ozero.enginescore.settings.OperaServerAddress

internal object BackupSettingsSerializer {

    fun serialize(s: BackupSettings): JSONObject {
        val obj = JSONObject()
        writeGeneralSettings(s, obj)
        writeEngineSettings(s, obj)
        return obj
    }

    private fun writeGeneralSettings(s: BackupSettings, obj: JSONObject) {
        s.splitMode?.let { obj.put("splitMode", it) }
        s.ipv6Enabled?.let { obj.put("ipv6Enabled", it) }
        s.autoStart?.let { obj.put("autoStart", it) }
        s.engineConfirmationRequired?.let { obj.put("engineConfirmationRequired", it) }
        s.manualEngine?.let { obj.put("manualEngine", it) }
        s.bydpiWinningArgs?.let { obj.put("bydpiWinningArgs", it) }
        s.urnetworkEnabled?.let { obj.put("urnetworkEnabled", it) }
        s.urnetworkJwt?.let { obj.put("urnetworkJwt", it) }
        s.customDnsServers?.let { obj.put("customDnsServers", it) }
        s.hostsMode?.let { obj.put("hostsMode", it) }
        s.hostsList?.let { obj.put("hostsList", it) }
        s.uiLocaleTag?.let { obj.put("uiLocaleTag", it) }
        s.appMode?.let { obj.put("appMode", it) }
        s.engineAutoPriority?.let { obj.put("engineAutoPriority", it) }
        s.trafficMode?.let { obj.put("trafficMode", it) }
    }

    private fun writeEngineSettings(s: BackupSettings, obj: JSONObject) {
        s.bydpiUseUiMode?.let { obj.put("bydpiUseUiMode", it) }
        s.bydpiUiSettingsJson?.let { obj.put("bydpiUiSettingsJson", it) }
        s.bydpiDefaultAccepted?.let { obj.put("bydpiDefaultAccepted", it) }
        s.urnetworkCountryCode?.let { obj.put("urnetworkCountryCode", it) }
        s.fptnToken?.let { obj.put("fptnToken", it) }
        s.operaRegion?.let { obj.put("operaRegion", it) }
        s.operaSelection?.let { obj.put("operaSelection", it) }
        s.operaServerAddress?.let { obj.put("operaServerAddress", it) }
        s.operaAutoEnabled?.let { obj.put("operaAutoEnabled", it) }
        s.gfVpnOptions?.let { obj.put("gfVpnOptions", it) }
        s.routingConfigJson?.let { obj.put("routingConfigJson", it) }
    }

    fun deserialize(s: JSONObject): BackupSettings =
        BackupSettings(
            splitMode = s.nonEmptyStringOrNull("splitMode"),
            ipv6Enabled = s.booleanOrNull("ipv6Enabled"),
            autoStart = s.booleanOrNull("autoStart"),
            engineConfirmationRequired = s.booleanOrNull("engineConfirmationRequired"),
            manualEngine = s.nonEmptyStringOrNull("manualEngine"),
            bydpiWinningArgs = s.nonEmptyStringOrNull("bydpiWinningArgs"),
            urnetworkEnabled = s.booleanOrNull("urnetworkEnabled"),
            urnetworkJwt = s.nonEmptyStringOrNull("urnetworkJwt"),
            customDnsServers = s.nonEmptyStringOrNull("customDnsServers"),
            hostsMode = s.nonEmptyStringOrNull("hostsMode"),
            hostsList = s.nonEmptyStringOrNull("hostsList"),
            uiLocaleTag = s.nonEmptyStringOrNull("uiLocaleTag"),
            appMode = s.nonEmptyStringOrNull("appMode"),
            engineAutoPriority = s.nonEmptyStringOrNull("engineAutoPriority"),
            trafficMode = s.nonEmptyStringOrNull("trafficMode"),
            bydpiUseUiMode = s.booleanOrNull("bydpiUseUiMode"),
            bydpiUiSettingsJson = s.nonEmptyStringOrNull("bydpiUiSettingsJson"),
            bydpiDefaultAccepted = s.booleanOrNull("bydpiDefaultAccepted"),
            urnetworkCountryCode = s.nonEmptyStringOrNull("urnetworkCountryCode"),
            fptnToken = s.nonEmptyStringOrNull("fptnToken"),
            operaRegion = s.optString("operaRegion").takeIf { it in setOf("EU", "AS", "AM") },
            operaSelection = s.optString("operaSelection").takeIf { it in setOf("first", "random", "fastest") },
            operaServerAddress = s.optString("operaServerAddress").takeIf(OperaServerAddress::isValid),
            operaAutoEnabled = s.booleanOrNull("operaAutoEnabled"),
            gfVpnOptions = s.nonEmptyStringOrNull("gfVpnOptions"),
            routingConfigJson = if (s.has("routingConfigJson") && !s.isNull("routingConfigJson")) {
                s.optString("routingConfigJson")
            } else {
                null
            },
        )
}

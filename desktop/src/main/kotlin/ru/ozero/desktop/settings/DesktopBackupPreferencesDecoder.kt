package ru.ozero.desktop.settings

import org.json.JSONObject
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopProvideNetwork
import ru.ozero.enginefptn.FptnBypassMethod
import java.io.IOException

internal object DesktopBackupPreferencesDecoder {
    fun decode(
        preferencesJson: JSONObject,
        hasFptnSettings: Boolean,
        hasWarpTransport: Boolean,
        hasSingboxPolicy: Boolean,
    ): DesktopUserPreferences = try {
        val identity = decodeIdentity(preferencesJson)
        DesktopUserPreferences(
            languageTag = preferencesJson.optString("languageTag").takeIf { preferencesJson.has("languageTag") },
            lastTabId = preferencesJson.optString("lastTabId").takeIf { preferencesJson.has("lastTabId") },
            lastEngineId = preferencesJson.optString("lastEngineId")
                .takeIf { !identity.removedLast && preferencesJson.has("lastEngineId") },
            selectedServerId = preferencesJson.optString("selectedServerId")
                .takeIf { !identity.removedLast && preferencesJson.has("selectedServerId") },
            fptnServerId = preferencesJson.optString("fptnServerId").takeIf { preferencesJson.has("fptnServerId") },
            fptnSniDomain = preferencesJson.optString("fptnSniDomain", DEFAULT_FPTN_SNI_DOMAIN),
            fptnBypassMethod = if (hasFptnSettings) {
                FptnBypassMethod.valueOf(preferencesJson.getString("fptnBypassMethod"))
            } else {
                FptnBypassMethod.DEFAULT
            },
            fptnReconnectOnNetworkChange = preferencesJson.optBoolean("fptnReconnectOnNetworkChange", true),
            fptnReconnectOnIpChange = preferencesJson.optBoolean("fptnReconnectOnIpChange", false),
            fptnMaxReconnectAttempts = preferencesJson.optString("fptnMaxReconnectAttempts", "5").toInt(),
            fptnReconnectPauseSeconds = preferencesJson.optString("fptnReconnectPauseSeconds", "2").toInt(),
            fptnResetServerOnDisconnect = preferencesJson.optBoolean("fptnResetServerOnDisconnect", true),
            autoConnect = identity.allowAutoConnect && preferencesJson.optBoolean("autoConnect", false),
            ipv6Enabled = preferencesJson.optBoolean("ipv6Enabled", false),
            dnsPresetId = preferencesJson.optString("dnsPresetId", "cf"),
            splitTunnelMode = runCatching {
                DesktopSplitTunnelMode.valueOf(preferencesJson.optString("splitTunnelMode", "ALL"))
            }.getOrDefault(DesktopSplitTunnelMode.ALL),
            manualEngineId = identity.manualEngineId,
            warpTransportId = decodeTransport(preferencesJson, hasWarpTransport, identity.manualEngineId),
            engineAutoPriority = identity.priority.order,
            desktopProxyChainEnabled = preferencesJson.optBoolean("desktopProxyChainEnabled", false),
            singboxChainProfileIds = preferencesJson.optString("singboxChainProfileIds")
                .takeIf { preferencesJson.has("singboxChainProfileIds") }
                ?.split(',') ?: emptyList(),
            operaRegion = preferencesJson.optString("operaRegion", "EU"),
            operaSelection = preferencesJson.optString("operaSelection", "FASTEST"),
            operaServerAddress = preferencesJson.optString("operaServerAddress")
                .takeIf { preferencesJson.has("operaServerAddress") },
            singboxSortByName = preferencesJson.optBoolean("singboxSortByName", false),
            singboxProbeTimeoutSeconds = preferencesJson.optString("singboxProbeTimeoutSeconds", "3").toInt(),
            singboxAutoSelect = preferencesJson.optBoolean("singboxAutoSelect", false),
            singboxSelectionId = decodeSelection(preferencesJson, hasSingboxPolicy),
            singboxAutoGroupId = preferencesJson.optString("singboxAutoGroupId").takeIf {
                preferencesJson.has("singboxAutoGroupId")
            },
            singboxPinnedProfileId = preferencesJson.optString("singboxPinnedProfileId").takeIf {
                preferencesJson.has("singboxPinnedProfileId")
            },
            singboxExcludedCountriesByGroup = decodeSingboxCountryExclusions(
                preferencesJson.optString("singboxExcludedCountries", "{}"),
            ),
            urNetworkTermsAccepted = preferencesJson.optBoolean("urNetworkTermsAccepted", false),
            urNetworkPerformance = preferencesJson.optString("urNetworkPerformance").takeIf {
                preferencesJson.has("urNetworkPerformance")
            }?.let(ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopPerformanceSettings::decode),
            urNetworkLocation = preferencesJson.optString("urNetworkLocation").takeIf {
                preferencesJson.has("urNetworkLocation")
            }?.let(ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopLocationChoice::decode),
            urNetworkProvideNetwork = preferencesJson.optString("urNetworkProvideNetwork").takeIf {
                preferencesJson.has("urNetworkProvideNetwork")
            }?.let(ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopProvideNetwork::valueOf)
                ?: UrnetworkDesktopProvideNetwork.WIFI,
            colorMode = decodeColorMode(preferencesJson),
        )
    } catch (_: IllegalArgumentException) {
        throw IOException("Backup preferences are invalid")
    }

    private data class Identity(
        val removedLast: Boolean,
        val priority: DesktopStoredPriority,
        val allowAutoConnect: Boolean,
        val manualEngineId: String?,
    )

    private fun decodeIdentity(value: JSONObject): Identity {
        val removedLast = removedDesktopEngine(value.optString("lastEngineId"))
        val priority = parseDesktopPriority(
            value.optString("engineAutoPriority").takeIf { value.has("engineAutoPriority") },
        )
        require(priority.valid) { "Unsupported desktop engine priority" }
        val allowAutoConnect = priority.allowsAutoConnect(
            value.optString("manualEngineId"), value.optString("lastEngineId"),
        )
        val manual = value.optString("manualEngineId").takeIf { value.has("manualEngineId") }?.let { engineId ->
            when {
                removedDesktopEngine(engineId) -> null
                engineId in DESKTOP_SELECTABLE_ENGINE_IDS -> engineId
                else -> throw IllegalArgumentException("Unsupported desktop engine")
            }
        }
        return Identity(removedLast, priority, allowAutoConnect, manual)
    }

    private fun decodeSelection(value: JSONObject, hasSingboxPolicy: Boolean): String? =
        if (hasSingboxPolicy) {
            value.getString("singboxSelectionId").takeUnless { it.isEmpty() }
        } else {
            value.optString("selectedServerId").takeIf {
                value.optString("lastEngineId") == "singbox" && value.has("selectedServerId")
            }
        }

    private fun decodeTransport(value: JSONObject, hasWarpTransport: Boolean, manualEngineId: String?): String =
        when {
            hasWarpTransport -> value.getString("warpTransportId")
            manualEngineId == "MASQUE" -> "MASQUE"
            else -> "WARP"
        }

    private fun decodeColorMode(value: JSONObject): DesktopColorMode =
        if (value.has("colorMode")) DesktopColorMode.valueOf(value.getString("colorMode")) else DesktopColorMode.DARK
}

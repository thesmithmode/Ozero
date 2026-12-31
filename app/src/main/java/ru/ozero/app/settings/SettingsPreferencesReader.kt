package ru.ozero.app.settings

import androidx.datastore.preferences.core.Preferences
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.GfVpnOptions
import ru.ozero.enginescore.settings.HostsMode
import ru.ozero.enginescore.settings.OperaServerAddress
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode

internal fun Preferences.toSettingsModel(): SettingsModel = SettingsModel(
    splitMode = readSplitMode(),
    ipv6Enabled = this[SettingsKeys.IPV6_ENABLED] ?: SettingsModel.DEFAULT_IPV6_ENABLED,
    engineConfirmationRequired = requiresEngineConfirmation(),
    autoStart = !requiresEngineConfirmation() &&
        (this[SettingsKeys.AUTO_START] ?: SettingsModel.DEFAULT_AUTO_START),
    trafficMode = readTrafficMode(),
    manualEngine = readManualEngine(),
    warpTransport = when (this[SettingsKeys.WARP_TRANSPORT]) {
        EngineId.MASQUE.name -> EngineId.MASQUE
        EngineId.WARP.name -> EngineId.WARP
        else -> if (readManualEngine() == EngineId.MASQUE) EngineId.MASQUE else EngineId.WARP
    },
    operaRegion = readOperaRegion(),
    operaSelection = this[SettingsKeys.OPERA_SELECTION]
        ?.takeIf { it in setOf("first", "random", "fastest") } ?: "fastest",
    operaServerAddress = this[SettingsKeys.OPERA_SERVER_ADDRESS]
        ?.takeIf(OperaServerAddress::isValid),
    gfVpnOptions = GfVpnOptions.decode(this[SettingsKeys.GFVPN_OPTIONS]),
    routingConfigJson = this[SettingsKeys.ROUTING_CONFIG_JSON],
    engineAutoPriority = readEngineAutoPriority(),
    singboxUseByeDpiUpstream = this[SettingsKeys.SINGBOX_USE_BYEDPI_UPSTREAM] ?: false,
    urnetworkEnabled = this[SettingsKeys.URNETWORK_ENABLED] ?: SettingsModel.DEFAULT_URNETWORK_ENABLED,
    urnetworkJwt = this[SettingsKeys.URNETWORK_JWT],
    urnetworkCountryCode = readUrnetworkCountryCode(),
    byedpiWinningArgs = this[SettingsKeys.BYDPI_WINNING_ARGS],
    byedpiDefaultAccepted = this[SettingsKeys.BYDPI_DEFAULT_ACCEPTED]
        ?: SettingsModel.DEFAULT_BYEDPI_DEFAULT_ACCEPTED,
    byedpiUseUiMode = this[SettingsKeys.BYDPI_USE_UI_MODE]
        ?: SettingsModel.DEFAULT_BYEDPI_USE_UI_MODE,
    byedpiUiSettings = ByeDpiUiSettings.fromJson(this[SettingsKeys.BYDPI_UI_SETTINGS_JSON]),
    customDnsServers = readCustomDnsServers(),
    hostsMode = readHostsMode(),
    hosts = readHosts(),
    uiLocaleTag = this[SettingsKeys.UI_LOCALE_TAG],
    appMode = readAppMode(),
    killswitchEnabled = this[SettingsKeys.KILLSWITCH_ENABLED]
        ?: SettingsModel.DEFAULT_KILLSWITCH_ENABLED,
    alwaysOnBannerDismissed = this[SettingsKeys.ALWAYS_ON_BANNER_DISMISSED]
        ?: SettingsModel.DEFAULT_ALWAYS_ON_BANNER_DISMISSED,
)

private fun Preferences.readCustomDnsServers(): List<String> {
    val raw = this[SettingsKeys.CUSTOM_DNS_SERVERS] ?: return SettingsModel.DEFAULT_CUSTOM_DNS_SERVERS
    return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() && isValidDnsAddress(it) }
}

private fun Preferences.readHostsMode(): HostsMode {
    val raw = this[SettingsKeys.HOSTS_MODE] ?: return SettingsModel.DEFAULT_HOSTS_MODE
    return runCatching { HostsMode.valueOf(raw) }.getOrDefault(SettingsModel.DEFAULT_HOSTS_MODE)
}

private fun Preferences.readHosts(): List<String> {
    val raw = this[SettingsKeys.HOSTS_LIST] ?: return SettingsModel.DEFAULT_HOSTS
    return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() && isValidHostname(it) }
}

private fun Preferences.readUrnetworkCountryCode(): String? =
    this[SettingsKeys.URNETWORK_COUNTRY_CODE]
        ?.trim()
        ?.uppercase()
        ?.takeIf { it.length == 2 && it.all { ch -> ch.isLetter() } }
        ?: SettingsModel.DEFAULT_URNETWORK_COUNTRY_CODE

private fun Preferences.readSplitMode(): SplitTunnelMode {
    val raw = this[SettingsKeys.SPLIT_MODE] ?: return SettingsModel.DEFAULT_SPLIT_MODE
    return runCatching { SplitTunnelMode.valueOf(raw) }
        .getOrDefault(SettingsModel.DEFAULT_SPLIT_MODE)
}

private fun Preferences.readTrafficMode(): TrafficMode {
    val raw = this[SettingsKeys.TRAFFIC_MODE] ?: return SettingsModel.DEFAULT_TRAFFIC_MODE
    return runCatching { TrafficMode.valueOf(raw) }
        .getOrDefault(SettingsModel.DEFAULT_TRAFFIC_MODE)
}

internal fun Preferences.readOperaRegion(): String =
    this[SettingsKeys.OPERA_REGION]?.takeIf { it in setOf("EU", "AS", "AM") } ?: "EU"

internal fun Preferences.readManualEngine(): EngineId? {
    val raw = this[SettingsKeys.MANUAL_ENGINE] ?: return null
    return runCatching { EngineId.valueOf(raw) }.getOrNull()
}

internal fun Preferences.readEngineAutoPriority(): List<EngineId> {
    val operaEnabled = this[SettingsKeys.OPERA_AUTO_ENABLED] == true
    val defaults = if (operaEnabled) {
        SettingsModel.DEFAULT_ENGINE_AUTO_PRIORITY + EngineId.OPERA
    } else {
        SettingsModel.DEFAULT_ENGINE_AUTO_PRIORITY
    }
    val raw = this[SettingsKeys.ENGINE_AUTO_PRIORITY] ?: return defaults
    val parsed = raw.split(",")
        .mapNotNull { name -> runCatching { EngineId.valueOf(name.trim()) }.getOrNull() }
        .filter { !it.isStub && (it != EngineId.OPERA || operaEnabled) }
        .distinct()
    if (parsed.isEmpty()) return defaults
    val missing = EngineId.entries.filter {
        !it.isStub && it !in parsed && (it != EngineId.OPERA || operaEnabled)
    }
    return parsed + missing
}

private fun Preferences.readAppMode(): AppMode {
    val raw = this[SettingsKeys.APP_MODE] ?: return SettingsModel.DEFAULT_APP_MODE
    return runCatching { AppMode.valueOf(raw) }.getOrDefault(SettingsModel.DEFAULT_APP_MODE)
}

private val HOSTNAME_REGEX = Regex("^[a-zA-Z0-9.\\-_:]+$")
private const val IPV4_OCTET = "(?:25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)"
private val IPV4_REGEX = Regex("^(?:$IPV4_OCTET\\.){3}$IPV4_OCTET$")
private val IPV6_HEX_REGEX = Regex("^[0-9a-fA-F:.]+$")

internal fun isValidDnsAddress(value: String): Boolean {
    if (value.contains(',')) return false
    if (IPV4_REGEX.matches(value)) return true
    return value.contains(':') &&
        IPV6_HEX_REGEX.matches(value) &&
        "http://[$value]/".toHttpUrlOrNull() != null
}

internal fun isValidHostname(value: String): Boolean {
    if (value.length > 253) return false
    return HOSTNAME_REGEX.matches(value)
}

package ru.ozero.desktop.settings

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Properties
import java.util.prefs.Preferences
import org.json.JSONObject
import ru.ozero.desktop.engines.fptn.isValidDesktopFptnSniDomain
import ru.ozero.desktop.engines.opera.OperaDesktopConfig
import ru.ozero.desktop.engines.opera.OperaServerAddress
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopLocationChoice
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopPerformanceSettings
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopProvideNetwork
import ru.ozero.enginefptn.FptnBypassMethod
import ru.ozero.enginewarp.DnsPresets

private const val MAX_IDENTIFIER_LENGTH = 128
private const val MAX_LANGUAGE_TAG_LENGTH = 63
private const val MAX_OPERA_ADDRESS_LENGTH = OperaServerAddress.MAX_STORED_LENGTH
internal const val DEFAULT_FPTN_SNI_DOMAIN = "ads.x5.ru"
internal const val MAX_SINGBOX_CHAIN_PROFILES = 8
private val IDENTIFIER = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
private val FPTN_SERVER_ID = Regex("fptn-[a-f0-9]{64}")
private val LANGUAGE_TAG = Regex("[A-Za-z]{2,8}(?:-[A-Za-z0-9]{1,8})*")

private fun isIdentifier(value: String): Boolean =
    value.length <= MAX_IDENTIFIER_LENGTH && IDENTIFIER.matches(value)

internal fun encodeSingboxCountryExclusions(value: Map<String, Set<String>>): String = JSONObject().apply {
    value.toSortedMap().forEach { (id, countries) -> put(id, countries.sorted().joinToString(",")) }
}.toString()

internal fun decodeSingboxCountryExclusions(value: String): Map<String, Set<String>> {
    val json = JSONObject(value)
    val keys = json.keys().asSequence().toList()
    require(keys.size <= 1000 && keys.all(::isIdentifier))
    return keys.associateWith { key ->
        val raw = json.get(key)
        require(raw is String)
        val values = if (raw.isEmpty()) emptyList() else raw.split(',')
        require(
            values.size <= 250 &&
                values.distinct().size == values.size &&
                values.all { ru.ozero.singboxfmt.normalizeSingboxCountry(it) == it },
        )
        values.toSet()
    }
}

private fun isFptnServerId(value: String): Boolean = FPTN_SERVER_ID.matches(value)

private fun isLanguageTag(value: String): Boolean =
    value.length <= MAX_LANGUAGE_TAG_LENGTH && LANGUAGE_TAG.matches(value)

/**
 * The complete allowlist of non-secret preferences persisted by the desktop client.
 * Persisted values are bounded nonsecret preferences; this type does not accept profiles or JSON.
 */
data class DesktopUserPreferences(
    val languageTag: String? = null,
    val lastTabId: String? = null,
    val lastEngineId: String? = null,
    val selectedServerId: String? = null,
    val autoConnect: Boolean = false,
    val splitTunnelMode: DesktopSplitTunnelMode = DesktopSplitTunnelMode.ALL,
    val ipv6Enabled: Boolean = false,
    val dnsPresetId: String = "cf",
    val manualEngineId: String? = null,
    val singboxChainProfileIds: List<String> = emptyList(),
    val engineAutoPriority: List<String> = DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY,
    val desktopProxyChainEnabled: Boolean = false,
    val operaRegion: String = "EU",
    val operaSelection: String = "FASTEST",
    val operaServerAddress: String? = null,
    val fptnSniDomain: String = DEFAULT_FPTN_SNI_DOMAIN,
    val fptnBypassMethod: FptnBypassMethod = FptnBypassMethod.DEFAULT,
    val fptnReconnectOnNetworkChange: Boolean = true,
    val fptnReconnectOnIpChange: Boolean = false,
    val fptnMaxReconnectAttempts: Int = 5,
    val fptnReconnectPauseSeconds: Int = 2,
    val fptnResetServerOnDisconnect: Boolean = true,
    val fptnServerId: String? = null,
    val singboxSortByName: Boolean = false,
    val urNetworkTermsAccepted: Boolean = false,
    val colorMode: DesktopColorMode = DesktopColorMode.DARK,
    val singboxAutoSelect: Boolean = false,
    val singboxAutoGroupId: String? = null,
    val singboxExcludedCountriesByGroup: Map<String, Set<String>> = emptyMap(),
    val singboxPinnedProfileId: String? = null,
    val singboxProbeTimeoutSeconds: Int = 3,
    val urNetworkPerformance: UrnetworkDesktopPerformanceSettings? = null,
    val urNetworkLocation: UrnetworkDesktopLocationChoice? = null,
    val urNetworkProvideNetwork: UrnetworkDesktopProvideNetwork = UrnetworkDesktopProvideNetwork.WIFI,
    val warpTransportId: String = if (manualEngineId == "MASQUE") "MASQUE" else "WARP",
    val singboxSelectionId: String? = selectedServerId.takeIf { lastEngineId == "singbox" },
) {
    init {
        require(fptnMaxReconnectAttempts in 1..10 && fptnReconnectPauseSeconds in 1..10)
        require(singboxProbeTimeoutSeconds in 1..10) { "sing-box probe timeout must be 1–10 seconds" }
        require(DnsPresets.ALL.any { it.id == dnsPresetId }) { "dnsPresetId must match a supported DNS preset" }
        require(languageTag == null || isLanguageTag(languageTag)) {
            "languageTag must be a short BCP 47-style language tag"
        }
        require(lastTabId == null || isIdentifier(lastTabId)) { "lastTabId must be a bounded identifier" }
        require(lastEngineId == null || isIdentifier(lastEngineId)) { "lastEngineId must be a bounded identifier" }
        require(selectedServerId == null || isIdentifier(selectedServerId)) {
            "selectedServerId must be a bounded identifier"
        }
        require(singboxSelectionId == null || isIdentifier(singboxSelectionId))
        require(singboxAutoGroupId == null || isIdentifier(singboxAutoGroupId))
        require(singboxPinnedProfileId == null || isIdentifier(singboxPinnedProfileId))
        require(
            singboxExcludedCountriesByGroup.size <= 1000 &&
                singboxExcludedCountriesByGroup.all { (id, countries) ->
                    isIdentifier(id) &&
                        countries.size <= 250 &&
                        countries.all { ru.ozero.singboxfmt.normalizeSingboxCountry(it) == it }
                },
        )
        require(warpTransportId == "WARP" || warpTransportId == "MASQUE")
        require(manualEngineId == null || manualEngineId in DESKTOP_SELECTABLE_ENGINE_IDS) {
            "manualEngineId must match a desktop engine identifier"
        }
        require(
            singboxChainProfileIds.size <= MAX_SINGBOX_CHAIN_PROFILES &&
                singboxChainProfileIds.all(::isIdentifier) &&
                singboxChainProfileIds.distinct().size == singboxChainProfileIds.size
        ) { "singboxChainProfileIds must be a bounded unique list of profile IDs" }
        require(engineAutoPriority.isNotEmpty() && engineAutoPriority.size <= DESKTOP_SELECTABLE_ENGINE_IDS.size) {
            "engineAutoPriority must contain a bounded non-empty engine order"
        }
        require(
            engineAutoPriority.all { it in DESKTOP_SELECTABLE_ENGINE_IDS } &&
                engineAutoPriority.distinct().size == engineAutoPriority.size
        ) {
            "engineAutoPriority must contain unique desktop engine identifiers"
        }
        require(operaRegion in setOf("EU", "AS", "AM")) { "operaRegion must be a supported region" }
        require(operaSelection in setOf("FIRST", "RANDOM", "FASTEST")) {
            "operaSelection must be a supported server selection"
        }
        require(
            operaServerAddress == null ||
                (
                    operaServerAddress.length <= MAX_OPERA_ADDRESS_LENGTH &&
                        runCatching {
                            OperaDesktopConfig.parse(JSONObject().put("serverAddress", operaServerAddress).toString())
                        }.isSuccess
                    )
        ) { "operaServerAddress must be a valid pinned server entry" }
        require(isValidDesktopFptnSniDomain(fptnSniDomain)) {
            "fptnSniDomain must be a valid hostname"
        }
        require(fptnServerId == null || isFptnServerId(fptnServerId)) {
            "fptnServerId must be an opaque FPTN server identifier"
        }
    }
}

/**
 * Stores only [DesktopUserPreferences] in the user's OS config directory.
 *
 * Values are plain text preferences and must never contain VPN profiles, imported JSON,
 * tokens, passwords, or other credentials. Pass stable server IDs, not connection data.
 * Writes use a same-directory temporary file and require an atomic rename; if the filesystem
 * cannot provide one, [save] fails while leaving the previous file intact.
 */
class DesktopPreferencesStore(
    file: Path = DesktopPaths.current.preferences(),
) {

    @Volatile
    internal var initialReadFailed = false
        private set

    private val settingsFile = file.toAbsolutePath().normalize()
    private val directory = settingsFile.parent
        ?: throw IllegalArgumentException("Settings file must have a parent directory")

    internal val pendingAutoStartDisable = DesktopAutoStartDisableReceiptStore(
        directory = directory,
        autoConnectKey = KEY_AUTO_CONNECT,
        readProperties = { rejectMalformed ->
            readSettingsProperties(rejectMalformed = rejectMalformed, requireKnownPresence = true)
        },
        writeProperties = { replacePreferencesBytes(DesktopPreferencesFile.encode(it)) },
    )

    /** Loads known keys only; missing or malformed values fall back to defaults. */
    @Throws(IOException::class)
    fun load(): DesktopUserPreferences {
        return preferencesFrom(readSettingsProperties())
    }

    @Throws(IOException::class)
    internal fun loadForStartup(): DesktopUserPreferences = readForStartup().second

    // Startup tolerates a damaged file; a backup must never advertise that fallback as saved settings.
    @Throws(IOException::class)
    internal fun loadForBackup(): DesktopUserPreferences =
        preferencesFrom(readSettingsProperties(rejectMalformed = true, requireKnownPresence = true))

    @Throws(IOException::class)
    internal fun loadMigratingLegacySetup(
        readLegacyMarker: () -> Boolean = { hasLegacySetupMarker() },
    ): DesktopUserPreferences {
        val (properties, preferences) = readForStartup()
        if (initialReadFailed) return preferences
        val legacyExists = try {
            readLegacyMarker()
        } catch (_: Exception) {
            return preferences
        }
        if (!legacyExists) return preferences
        if (properties == null) {
            try {
                save(preferences)
            } catch (_: IOException) {
                return preferences
            }
        }
        clearLegacySetupMarker()
        return preferences
    }

    private fun readForStartup(): Pair<Properties?, DesktopUserPreferences> {
        initialReadFailed = true
        if (Files.isRegularFile(directory)) return null to DesktopUserPreferences()
        val properties = try {
            readSettingsProperties(rejectMalformed = true, requireKnownPresence = true)
        } catch (_: DesktopPreferencesFile.Malformed) {
            return null to DesktopUserPreferences()
        }
        val preferences = preferencesFrom(properties)
        initialReadFailed = properties == null && !Files.notExists(settingsFile, LinkOption.NOFOLLOW_LINKS)
        return properties to preferences
    }

    private fun readSettingsProperties(
        rejectMalformed: Boolean = false,
        requireKnownPresence: Boolean = false,
    ): Properties? = DesktopPreferencesFile.read(
        settingsFile,
        MAX_FILE_SIZE_BYTES,
        rejectMalformed,
        requireKnownPresence,
    )

    private fun preferencesFrom(properties: Properties?): DesktopUserPreferences {
        if (properties == null) return DesktopUserPreferences()
        val removedLast = removedDesktopEngine(properties.getProperty(KEY_LAST_ENGINE_ID))
        val priority = parseDesktopPriority(properties.getProperty(KEY_ENGINE_AUTO_PRIORITY))
        val allowAutoConnect = priority.allowsAutoConnect(
            properties.getProperty(KEY_MANUAL_ENGINE_ID),
            properties.getProperty(KEY_LAST_ENGINE_ID),
        )
        return DesktopUserPreferences(
            languageTag = properties.getProperty(KEY_LANGUAGE_TAG)?.takeIf(::isLanguageTag),
            lastTabId = properties.getProperty(KEY_LAST_TAB_ID)?.takeIf(::isIdentifier),
            lastEngineId = properties.getProperty(KEY_LAST_ENGINE_ID)?.takeIf {
                !removedLast && isIdentifier(it)
            },
            selectedServerId = properties.getProperty(KEY_SELECTED_SERVER_ID)?.takeIf {
                !removedLast && isIdentifier(it)
            },
            singboxSelectionId = if (properties.containsKey(KEY_SINGBOX_SELECTION_ID)) {
                properties.getProperty(KEY_SINGBOX_SELECTION_ID)?.takeIf(::isIdentifier)
            } else {
                properties.getProperty(KEY_SELECTED_SERVER_ID)?.takeIf {
                    properties.getProperty(KEY_LAST_ENGINE_ID) == "singbox" && isIdentifier(it)
                }
            },
            autoConnect = allowAutoConnect && properties.getProperty(KEY_AUTO_CONNECT) == "true",
            splitTunnelMode = properties.getProperty(KEY_SPLIT_TUNNEL_MODE)
                ?.let { runCatching { DesktopSplitTunnelMode.valueOf(it) }.getOrNull() }
                ?: DesktopSplitTunnelMode.ALL,
            ipv6Enabled = properties.getProperty(KEY_IPV6_ENABLED) == "true",
            dnsPresetId = properties.getProperty(KEY_DNS_PRESET_ID)
                ?.takeIf { id -> DnsPresets.ALL.any { it.id == id } } ?: "cf",
            manualEngineId = properties.getProperty(KEY_MANUAL_ENGINE_ID)
                ?.takeIf { it in DESKTOP_SELECTABLE_ENGINE_IDS },
            warpTransportId = readWarpTransport(properties),
            singboxChainProfileIds = DesktopPreferencesChainIds.read(
                properties, KEY_SINGBOX_CHAIN_PROFILE_IDS, false, ::isIdentifier,
            ),
            engineAutoPriority = priority.order,
            desktopProxyChainEnabled = properties.getProperty(KEY_DESKTOP_PROXY_CHAIN_ENABLED) == "true",
            operaRegion = properties.getProperty(KEY_OPERA_REGION)?.takeIf { it in setOf("EU", "AS", "AM") } ?: "EU",
            operaSelection = properties.getProperty(KEY_OPERA_SELECTION)
                ?.takeIf { it in setOf("FIRST", "RANDOM", "FASTEST") } ?: "FASTEST",
            operaServerAddress = properties.getProperty(KEY_OPERA_SERVER_ADDRESS)?.takeIf { address ->
                address.length <= MAX_OPERA_ADDRESS_LENGTH &&
                    runCatching {
                        OperaDesktopConfig.parse(JSONObject().put("serverAddress", address).toString())
                    }.isSuccess
            },
            fptnSniDomain = properties.getProperty(KEY_FPTN_SNI_DOMAIN)
                ?.takeIf(::isValidDesktopFptnSniDomain)
                ?: DEFAULT_FPTN_SNI_DOMAIN,
            fptnBypassMethod = FptnBypassMethod.fromStrategyName(properties.getProperty(KEY_FPTN_BYPASS_METHOD, "SNI")),
            fptnReconnectOnNetworkChange = properties.getProperty("fptnReconnectOnNetworkChange") != "false",
            fptnReconnectOnIpChange = properties.getProperty("fptnReconnectOnIpChange") == "true",
            fptnMaxReconnectAttempts = properties.getProperty("fptnMaxReconnectAttempts")
                ?.toIntOrNull()?.takeIf { it in 1..10 } ?: 5,
            fptnReconnectPauseSeconds = properties.getProperty("fptnReconnectPauseSeconds")
                ?.toIntOrNull()?.takeIf { it in 1..10 } ?: 2,
            fptnResetServerOnDisconnect = properties.getProperty("fptnResetServerOnDisconnect") != "false",
            fptnServerId = properties.getProperty(KEY_FPTN_SERVER_ID)?.takeIf(::isFptnServerId),
            singboxSortByName = properties.getProperty(KEY_SINGBOX_SORT_BY_NAME) == "true",
            singboxProbeTimeoutSeconds = properties.getProperty(KEY_SINGBOX_PROBE_TIMEOUT_SECONDS)
                ?.toIntOrNull()?.takeIf { it in 1..10 } ?: 3,
            singboxAutoSelect = properties.getProperty(KEY_SINGBOX_AUTO_SELECT) == "true",
            singboxAutoGroupId = properties.getProperty(KEY_SINGBOX_AUTO_GROUP_ID)?.takeIf(::isIdentifier),
            singboxPinnedProfileId = properties.getProperty(KEY_SINGBOX_PINNED_PROFILE_ID)?.takeIf(::isIdentifier),
            singboxExcludedCountriesByGroup = readSingboxCountryExclusions(properties),
            urNetworkTermsAccepted = properties.getProperty(KEY_URNETWORK_TERMS_ACCEPTED) == "true",
            urNetworkPerformance = properties.getProperty(KEY_URNETWORK_PERFORMANCE)?.let {
                runCatching { UrnetworkDesktopPerformanceSettings.decode(it) }.getOrNull()
            },
            urNetworkLocation = readUrnetworkLocation(properties),
            urNetworkProvideNetwork = properties.getProperty(KEY_URNETWORK_PROVIDE_NETWORK)
                ?.let { runCatching { UrnetworkDesktopProvideNetwork.valueOf(it) }.getOrNull() }
                ?: UrnetworkDesktopProvideNetwork.WIFI,
            colorMode = properties.getProperty(KEY_COLOR_MODE)
                ?.let { runCatching { DesktopColorMode.valueOf(it) }.getOrNull() }
                ?: DesktopColorMode.DARK,
        )
    }

    /** Atomically replaces the preferences file with the allowlisted values in [preferences]. */
    @Throws(IOException::class)
    fun save(preferences: DesktopUserPreferences) = save(preferences, onboardingPending = false)

    internal fun onboardingPending(): Boolean = readSettingsProperties()?.getProperty(KEY_ONBOARDING_PENDING) == "true"

    @JvmOverloads
    internal fun save(
        preferences: DesktopUserPreferences,
        onboardingPending: Boolean,
        pendingDisable: DesktopAutoStartDisableReceipt? =
            pendingAutoStartDisable.preserveForSave(preferences.autoConnect),
    ) {
        if (initialReadFailed) throw IOException("Desktop preferences have not been loaded")
        saveForValidatedRestore(preferences, onboardingPending, pendingDisable)
    }

    internal fun saveForValidatedRestore(
        preferences: DesktopUserPreferences, onboardingPending: Boolean,
        receipt: DesktopAutoStartDisableReceipt? = pendingAutoStartDisable.preserveForSave(preferences.autoConnect),
    ) {
        require(receipt == null || !preferences.autoConnect)
        val properties = preferenceFields(preferences).apply {
            if (onboardingPending) setProperty(KEY_ONBOARDING_PENDING, "true")
            receipt?.let { setProperty(DesktopAutoStartDisableReceiptStore.KEY, it.encode()) }
        }
        replacePreferencesBytes(DesktopPreferencesFile.encode(properties))
    }

    internal fun validatedRestoreCommitted() {
        initialReadFailed = false
    }

    internal fun saveChange(
        previous: DesktopUserPreferences,
        login: DesktopLoginChange? = null,
        change: (DesktopUserPreferences) -> DesktopUserPreferences,
    ): DesktopUserPreferences {
        val receipt = login?.pendingDisable
        if (!initialReadFailed) {
            val updated = change(previous)
            require(receipt == null || !updated.autoConnect)
            if (receipt == null) save(updated) else save(updated, onboardingPending = false, pendingDisable = receipt)
            login?.applyRegistration()
            return updated
        }
        val saved = DesktopPreferenceChanges.write {
            val stored = readSettingsProperties(rejectMalformed = true, requireKnownPresence = true)
                ?: throw IOException("Cannot recover missing desktop preferences")
            val recovered = preferencesFrom(stored)
            val updated = change(recovered)
            require(receipt == null || !updated.autoConnect)
            if (!recovered.autoConnect) stored.setProperty(KEY_AUTO_CONNECT, "false")
            if (removedDesktopEngine(stored.getProperty(KEY_LAST_ENGINE_ID))) {
                stored.remove(KEY_SELECTED_SERVER_ID)
            }
            stored.applyPreferenceChange(
                preferenceFields(recovered),
                preferenceFields(updated),
                setOf(KEY_OPERA_REGION, KEY_OPERA_SELECTION, KEY_OPERA_SERVER_ADDRESS),
            )
            if (updated.manualEngineId != recovered.manualEngineId) {
                stored.setProperty(KEY_WARP_TRANSPORT_ID, updated.warpTransportId)
            }
            if (login != null) stored.setProperty(KEY_AUTO_CONNECT, updated.autoConnect.toString())
            receipt?.let { stored.setProperty(DesktopAutoStartDisableReceiptStore.KEY, it.encode()) }
            val merged = preferencesFrom(stored)
            login?.requireEffectiveAutoConnect(updated.autoConnect, merged.autoConnect)
            if (merged.autoConnect) stored.remove(DesktopAutoStartDisableReceiptStore.KEY)
            DesktopPreferencesFile.writeLocal(
                settingsFile, DesktopPreferencesFile.encode(stored), MAX_FILE_SIZE_BYTES,
                TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX,
            )
            merged
        }
        login?.applyRegistration()
        initialReadFailed = false
        return saved
    }

    private fun preferenceFields(preferences: DesktopUserPreferences): Properties {
        return Properties().apply {
            preferences.languageTag?.let { setProperty(KEY_LANGUAGE_TAG, it) }
            preferences.lastTabId?.let { setProperty(KEY_LAST_TAB_ID, it) }
            preferences.lastEngineId?.let { setProperty(KEY_LAST_ENGINE_ID, it) }
            preferences.selectedServerId?.let { setProperty(KEY_SELECTED_SERVER_ID, it) }
            if (preferences.singboxSelectionId != null || preferences.lastEngineId == "singbox") {
                setProperty(KEY_SINGBOX_SELECTION_ID, preferences.singboxSelectionId.orEmpty())
            }
            setProperty(KEY_AUTO_CONNECT, preferences.autoConnect.toString())
            setProperty(KEY_SPLIT_TUNNEL_MODE, preferences.splitTunnelMode.name)
            setProperty(KEY_IPV6_ENABLED, preferences.ipv6Enabled.toString())
            setProperty(KEY_DNS_PRESET_ID, preferences.dnsPresetId)
            if (preferences.singboxChainProfileIds.isNotEmpty()) {
                setProperty(KEY_SINGBOX_CHAIN_PROFILE_IDS, preferences.singboxChainProfileIds.joinToString(","))
            }
            preferences.manualEngineId?.let { setProperty(KEY_MANUAL_ENGINE_ID, it) }
            setProperty(KEY_WARP_TRANSPORT_ID, preferences.warpTransportId)
            setProperty(KEY_ENGINE_AUTO_PRIORITY, preferences.engineAutoPriority.joinToString(","))
            setProperty(KEY_DESKTOP_PROXY_CHAIN_ENABLED, preferences.desktopProxyChainEnabled.toString())
            setProperty(KEY_OPERA_REGION, preferences.operaRegion)
            setProperty(KEY_OPERA_SELECTION, preferences.operaSelection)
            preferences.operaServerAddress?.let { setProperty(KEY_OPERA_SERVER_ADDRESS, it) }
            setProperty(KEY_FPTN_SNI_DOMAIN, preferences.fptnSniDomain)
            setProperty(KEY_FPTN_BYPASS_METHOD, preferences.fptnBypassMethod.strategyName)
            setProperty("fptnReconnectOnNetworkChange", preferences.fptnReconnectOnNetworkChange.toString())
            setProperty("fptnReconnectOnIpChange", preferences.fptnReconnectOnIpChange.toString())
            setProperty("fptnMaxReconnectAttempts", preferences.fptnMaxReconnectAttempts.toString())
            setProperty("fptnReconnectPauseSeconds", preferences.fptnReconnectPauseSeconds.toString())
            setProperty("fptnResetServerOnDisconnect", preferences.fptnResetServerOnDisconnect.toString())
            preferences.fptnServerId?.let { setProperty(KEY_FPTN_SERVER_ID, it) }
            setProperty(KEY_SINGBOX_SORT_BY_NAME, preferences.singboxSortByName.toString())
            setProperty(KEY_SINGBOX_PROBE_TIMEOUT_SECONDS, preferences.singboxProbeTimeoutSeconds.toString())
            if (preferences.singboxAutoSelect) setProperty(KEY_SINGBOX_AUTO_SELECT, "true")
            preferences.singboxAutoGroupId?.let { setProperty(KEY_SINGBOX_AUTO_GROUP_ID, it) }
            preferences.singboxPinnedProfileId?.let { setProperty(KEY_SINGBOX_PINNED_PROFILE_ID, it) }
            if (preferences.singboxExcludedCountriesByGroup.isNotEmpty()) {
                setProperty(
                    KEY_SINGBOX_EXCLUDED_COUNTRIES,
                    encodeSingboxCountryExclusions(preferences.singboxExcludedCountriesByGroup),
                )
            }
            setProperty(KEY_URNETWORK_TERMS_ACCEPTED, preferences.urNetworkTermsAccepted.toString())
            preferences.urNetworkPerformance?.let { setProperty(KEY_URNETWORK_PERFORMANCE, it.encode()) }
            preferences.urNetworkLocation?.let { setProperty(KEY_URNETWORK_LOCATION, it.encode()) }
            if (preferences.urNetworkProvideNetwork != UrnetworkDesktopProvideNetwork.WIFI) {
                setProperty(KEY_URNETWORK_PROVIDE_NETWORK, preferences.urNetworkProvideNetwork.name)
            }
            setProperty(KEY_COLOR_MODE, preferences.colorMode.name)
        }
    }

    internal fun snapshot(): ByteArray? =
        DesktopPrivateFiles.snapshot(settingsFile, MAX_FILE_SIZE_BYTES.toInt(), "Desktop preferences file")

    internal fun restoreSnapshot(contents: ByteArray?) {
        if (Files.exists(settingsFile, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isRegularFile(settingsFile, LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IOException("Desktop preferences path is not a regular file")
        }
        if (contents == null) {
            DesktopPreferenceChanges.write { Files.deleteIfExists(settingsFile) }
        } else {
            replacePreferencesBytes(contents)
        }
    }

    private fun replacePreferencesBytes(contents: ByteArray) =
        DesktopPreferenceChanges.write {
            DesktopPreferencesFile.writeLocal(
                settingsFile, contents, MAX_FILE_SIZE_BYTES, TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX,
            )
        }

    /**
     * Exports the non-secret preference allowlist. VPN profiles and credentials are never included.
     */
    @Throws(IOException::class)
    fun exportBackup(path: Path, preferences: DesktopUserPreferences = loadForBackup()) {
        val destination = path.toAbsolutePath().normalize()
        if (destination == settingsFile) {
            throw IOException("A backup cannot overwrite the live preferences file")
        }

        val properties = Properties().apply {
            writeBackupPolicy(preferences)
            preferences.languageTag?.let { setProperty(KEY_LANGUAGE_TAG, it) }
            preferences.lastTabId?.let { setProperty(KEY_LAST_TAB_ID, it) }
            preferences.lastEngineId?.let { setProperty(KEY_LAST_ENGINE_ID, it) }
            preferences.selectedServerId?.let { setProperty(KEY_SELECTED_SERVER_ID, it) }
            setProperty(KEY_AUTO_CONNECT, preferences.autoConnect.toString())
            setProperty(KEY_IPV6_ENABLED, preferences.ipv6Enabled.toString())
            setProperty(KEY_DNS_PRESET_ID, preferences.dnsPresetId)
            if (preferences.singboxChainProfileIds.isNotEmpty()) {
                setProperty(KEY_SINGBOX_CHAIN_PROFILE_IDS, preferences.singboxChainProfileIds.joinToString(","))
            }
            setProperty(KEY_URNETWORK_TERMS_ACCEPTED, preferences.urNetworkTermsAccepted.toString())
            setProperty(KEY_COLOR_MODE, preferences.colorMode.name)
        }
        val contents = ByteArrayOutputStream().also {
            properties.store(it, "Ozero desktop preferences backup; non-secret values only")
        }.toByteArray()
        DesktopPreferencesBackupFile.write(
            destination,
            contents,
            MAX_FILE_SIZE_BYTES,
            TEMP_FILE_PREFIX,
            TEMP_FILE_SUFFIX,
        )
    }

    /**
     * Validates a versioned backup, imports only allowlisted non-secret preferences, and saves them.
     */
    @Throws(IOException::class)
    fun importBackup(path: Path): DesktopUserPreferences {
        val properties = DesktopPreferencesBackupFile.read(path, MAX_FILE_SIZE_BYTES)

        val backupVersion = validateBackupVersion(properties)
        val singboxAutoSelect = readBackupAutomaticSelection(properties, backupVersion)
        val legacyMode = properties.getProperty(KEY_APP_MODE)
        if (legacyMode != null && legacyMode !in setOf("SIMPLE", "EXPERT")) {
            throw IOException("Desktop preferences backup has an invalid app mode")
        }
        val autoConnect = when (properties.getProperty(KEY_AUTO_CONNECT)) {
            "true" -> true
            "false" -> false
            else -> throw IOException("Desktop preferences backup has an invalid auto-connect value")
        }
        val ipv6Enabled = when (properties.getProperty(KEY_IPV6_ENABLED)) {
            null, "false" -> false
            "true" -> true
            else -> throw IOException("Desktop preferences backup has an invalid IPv6 value")
        }
        val chainIds = DesktopPreferencesChainIds.read(
            properties, KEY_SINGBOX_CHAIN_PROFILE_IDS, true, ::isIdentifier,
        )
        val urNetworkTermsAccepted = when (properties.getProperty(KEY_URNETWORK_TERMS_ACCEPTED)) {
            null, "false" -> false
            "true" -> true
            else -> throw IOException("Desktop preferences backup has an invalid urNetwork terms value")
        }
        val colorMode = properties.getProperty(KEY_COLOR_MODE)
            ?.let { runCatching { DesktopColorMode.valueOf(it) }.getOrNull() }
            ?: if (properties.containsKey(KEY_COLOR_MODE)) {
                throw IOException("Desktop preferences backup has an invalid color mode")
            } else {
                DesktopColorMode.DARK
            }
        val localFptnServerId = load().fptnServerId

        val removedSelection = removedDesktopEngine(properties.getProperty(KEY_LAST_ENGINE_ID))
        val preferences = try {
            DesktopUserPreferences(
                languageTag = properties.getProperty(KEY_LANGUAGE_TAG),
                lastTabId = properties.getProperty(KEY_LAST_TAB_ID),
                lastEngineId = properties.getProperty(KEY_LAST_ENGINE_ID).takeUnless { removedSelection },
                selectedServerId = properties.getProperty(KEY_SELECTED_SERVER_ID).takeUnless { removedSelection },
                fptnServerId = localFptnServerId,
                autoConnect = !removedSelection && autoConnect,
                ipv6Enabled = ipv6Enabled,
                dnsPresetId = properties.getProperty(KEY_DNS_PRESET_ID)
                    ?.takeIf { id -> DnsPresets.ALL.any { it.id == id } } ?: "cf",
                singboxChainProfileIds = chainIds,
                urNetworkTermsAccepted = urNetworkTermsAccepted,
                colorMode = colorMode,
                singboxAutoSelect = singboxAutoSelect,
                singboxSelectionId = if (backupVersion == POLICY_BACKUP_SCHEMA_VERSION) {
                    properties.getProperty(KEY_SINGBOX_SELECTION_ID).takeUnless { it.isEmpty() }
                } else {
                    properties.getProperty(KEY_SELECTED_SERVER_ID).takeIf {
                        properties.getProperty(KEY_LAST_ENGINE_ID) == "singbox"
                    }
                },
                singboxAutoGroupId = properties.getProperty(KEY_SINGBOX_AUTO_GROUP_ID),
                singboxPinnedProfileId = properties.getProperty(KEY_SINGBOX_PINNED_PROFILE_ID),
                singboxExcludedCountriesByGroup = decodeSingboxCountryExclusions(
                    properties.getProperty(KEY_SINGBOX_EXCLUDED_COUNTRIES) ?: "{}",
                ),
            )
        } catch (invalid: Exception) {
            throw IOException("Desktop preferences backup contains invalid values", invalid)
        }
        save(preferences)
        return preferences
    }

    companion object {
        private fun readUrnetworkLocation(properties: Properties): UrnetworkDesktopLocationChoice? =
            properties.getProperty(KEY_URNETWORK_LOCATION)?.let {
                runCatching { UrnetworkDesktopLocationChoice.decode(it) }.getOrNull()
            }

        private fun readWarpTransport(properties: Properties): String =
            properties.getProperty(KEY_WARP_TRANSPORT_ID)
                ?.takeIf { it == "WARP" || it == "MASQUE" }
                ?: if (properties.getProperty(KEY_MANUAL_ENGINE_ID) == "MASQUE") "MASQUE" else "WARP"

        private fun readBackupAutomaticSelection(properties: Properties, backupVersion: String?): Boolean =
            if (backupVersion == AUTOMATIC_BACKUP_SCHEMA_VERSION || backupVersion == POLICY_BACKUP_SCHEMA_VERSION) {
                when (properties.getProperty(KEY_SINGBOX_AUTO_SELECT)) {
                    "true" -> true
                    "false" -> false
                    else -> throw IOException("Desktop preferences backup has an invalid sing-box auto-select mode")
                }
            } else {
                if (properties.containsKey(KEY_SINGBOX_AUTO_SELECT)) {
                    throw IOException("Desktop preferences backup contains unsupported fields")
                }
                false
            }

        private fun validateBackupVersion(properties: Properties): String? {
            val allowedKeys = setOf(
                KEY_BACKUP_SCHEMA_VERSION,
                KEY_LANGUAGE_TAG,
                KEY_LAST_TAB_ID,
                KEY_LAST_ENGINE_ID,
                KEY_SELECTED_SERVER_ID,
                KEY_AUTO_CONNECT,
                KEY_IPV6_ENABLED,
                KEY_DNS_PRESET_ID,
                KEY_SINGBOX_CHAIN_PROFILE_IDS,
                KEY_URNETWORK_TERMS_ACCEPTED,
                KEY_COLOR_MODE,
                KEY_SINGBOX_AUTO_SELECT,
                KEY_SINGBOX_SELECTION_ID,
                KEY_SINGBOX_AUTO_GROUP_ID,
                KEY_SINGBOX_PINNED_PROFILE_ID,
                KEY_SINGBOX_EXCLUDED_COUNTRIES,
                KEY_APP_MODE,
            )
            if (properties.stringPropertyNames().any { it !in allowedKeys }) {
                throw IOException("Desktop preferences backup contains unsupported fields")
            }
            val backupVersion = properties.getProperty(KEY_BACKUP_SCHEMA_VERSION)
            val missingAppMode = backupVersion == PREVIOUS_BACKUP_SCHEMA_VERSION &&
                !properties.containsKey(KEY_APP_MODE)
            if (backupVersion !in SUPPORTED_BACKUP_SCHEMA_VERSIONS || missingAppMode) {
                throw IOException("Desktop preferences backup version is unsupported")
            }
            validateBackupFields(properties, backupVersion)
            return backupVersion
        }

        private fun validateBackupFields(properties: Properties, backupVersion: String?) {
            val versionsWithoutAppMode = setOf(
                BACKUP_SCHEMA_VERSION, AUTOMATIC_BACKUP_SCHEMA_VERSION, POLICY_BACKUP_SCHEMA_VERSION,
            )
            val policyKeys = setOf(
                KEY_SINGBOX_SELECTION_ID, KEY_SINGBOX_AUTO_GROUP_ID,
                KEY_SINGBOX_PINNED_PROFILE_ID, KEY_SINGBOX_EXCLUDED_COUNTRIES,
            )
            val unexpectedMode = backupVersion in versionsWithoutAppMode && properties.containsKey(KEY_APP_MODE)
            val unexpectedPolicy = backupVersion != POLICY_BACKUP_SCHEMA_VERSION &&
                policyKeys.any(properties::containsKey)
            if (unexpectedMode || unexpectedPolicy) {
                throw IOException("Desktop preferences backup contains unsupported fields")
            }
            if (backupVersion == POLICY_BACKUP_SCHEMA_VERSION && !properties.containsKey(KEY_SINGBOX_SELECTION_ID)) {
                throw IOException("Desktop preferences backup has an invalid sing-box selection")
            }
        }

        private fun Properties.writeBackupPolicy(preferences: DesktopUserPreferences) {
            val hasPolicy = preferences.singboxSelectionId != null ||
                preferences.singboxAutoGroupId != null ||
                preferences.singboxPinnedProfileId != null ||
                preferences.singboxExcludedCountriesByGroup.isNotEmpty() ||
                preferences.lastEngineId == "singbox"
            val version = when {
                hasPolicy -> POLICY_BACKUP_SCHEMA_VERSION
                preferences.singboxAutoSelect -> AUTOMATIC_BACKUP_SCHEMA_VERSION
                else -> BACKUP_SCHEMA_VERSION
            }
            setProperty(KEY_BACKUP_SCHEMA_VERSION, version)
            if (version == POLICY_BACKUP_SCHEMA_VERSION) {
                setProperty(KEY_SINGBOX_AUTO_SELECT, preferences.singboxAutoSelect.toString())
                setProperty(KEY_SINGBOX_SELECTION_ID, preferences.singboxSelectionId.orEmpty())
                preferences.singboxAutoGroupId?.let { setProperty(KEY_SINGBOX_AUTO_GROUP_ID, it) }
                preferences.singboxPinnedProfileId?.let { setProperty(KEY_SINGBOX_PINNED_PROFILE_ID, it) }
                if (preferences.singboxExcludedCountriesByGroup.isNotEmpty()) {
                    val json = JSONObject()
                    preferences.singboxExcludedCountriesByGroup.toSortedMap().forEach { (id, countries) ->
                        json.put(id, countries.sorted().joinToString(","))
                    }
                    setProperty(KEY_SINGBOX_EXCLUDED_COUNTRIES, json.toString())
                }
            } else if (preferences.singboxAutoSelect) {
                setProperty(KEY_SINGBOX_AUTO_SELECT, "true")
            }
        }

        private fun readSingboxCountryExclusions(properties: Properties): Map<String, Set<String>> =
            runCatching {
                decodeSingboxCountryExclusions(properties.getProperty(KEY_SINGBOX_EXCLUDED_COUNTRIES) ?: "{}")
            }
                .getOrDefault(emptyMap())

        internal fun revision(): Long = DesktopPreferenceChanges.revision()

        internal fun observeChanges(listener: () -> Unit): AutoCloseable =
            DesktopPreferenceChanges.observeChanges(listener)

        internal fun hasLegacySetupMarker(): Boolean =
            Preferences.userRoot().node(LEGACY_PREFERENCES_NODE).get(LEGACY_APP_MODE_KEY, null) != null

        private const val KEY_ONBOARDING_PENDING = "onboardingPending"
        private const val KEY_LANGUAGE_TAG = "languageTag"
        private const val KEY_LAST_TAB_ID = "lastTabId"
        private const val KEY_LAST_ENGINE_ID = "lastEngineId"
        private const val KEY_SELECTED_SERVER_ID = "selectedServerId"
        private const val KEY_SINGBOX_SELECTION_ID = "singboxSelectionId"
        internal const val KEY_AUTO_CONNECT = "autoConnect"
        private const val KEY_SPLIT_TUNNEL_MODE = "splitTunnelMode"
        private const val KEY_IPV6_ENABLED = "ipv6Enabled"
        private const val KEY_DNS_PRESET_ID = "dnsPresetId"
        private const val KEY_BACKUP_SCHEMA_VERSION = "schemaVersion"
        private const val LEGACY_BACKUP_SCHEMA_VERSION = "1"
        private const val PREVIOUS_BACKUP_SCHEMA_VERSION = "2"
        private const val BACKUP_SCHEMA_VERSION = "3"
        private const val AUTOMATIC_BACKUP_SCHEMA_VERSION = "4"
        private const val POLICY_BACKUP_SCHEMA_VERSION = "5"
        private val SUPPORTED_BACKUP_SCHEMA_VERSIONS = setOf(
            LEGACY_BACKUP_SCHEMA_VERSION,
            PREVIOUS_BACKUP_SCHEMA_VERSION,
            BACKUP_SCHEMA_VERSION,
            AUTOMATIC_BACKUP_SCHEMA_VERSION,
            POLICY_BACKUP_SCHEMA_VERSION,
        )
        private const val KEY_MANUAL_ENGINE_ID = "manualEngineId"
        private const val KEY_WARP_TRANSPORT_ID = "warpTransportId"
        private const val KEY_SINGBOX_CHAIN_PROFILE_IDS = "singboxChainProfileIds"
        private const val KEY_ENGINE_AUTO_PRIORITY = "engineAutoPriority"
        private const val KEY_DESKTOP_PROXY_CHAIN_ENABLED = "desktopProxyChainEnabled"
        private const val KEY_OPERA_REGION = "operaRegion"
        private const val KEY_OPERA_SELECTION = "operaSelection"
        private const val KEY_OPERA_SERVER_ADDRESS = "operaServerAddress"
        private const val KEY_FPTN_SNI_DOMAIN = "fptnSniDomain"
        private const val KEY_FPTN_BYPASS_METHOD = "fptnBypassMethod"
        private const val KEY_FPTN_SERVER_ID = "fptnServerId"
        private const val KEY_SINGBOX_SORT_BY_NAME = "singboxSortByName"
        private const val KEY_SINGBOX_PROBE_TIMEOUT_SECONDS = "singboxProbeTimeoutSeconds"
        private const val KEY_SINGBOX_AUTO_SELECT = "singboxAutoSelect"
        private const val KEY_SINGBOX_AUTO_GROUP_ID = "singboxAutoGroupId"
        private const val KEY_SINGBOX_PINNED_PROFILE_ID = "singboxPinnedProfileId"
        private const val KEY_SINGBOX_EXCLUDED_COUNTRIES = "singboxExcludedCountries"
        private const val KEY_URNETWORK_TERMS_ACCEPTED = "urNetworkTermsAccepted"
        private const val KEY_URNETWORK_PERFORMANCE = "urNetworkPerformance"
        private const val KEY_URNETWORK_LOCATION = "urNetworkLocation"
        private const val KEY_URNETWORK_PROVIDE_NETWORK = "urNetworkProvideNetwork"
        private const val KEY_COLOR_MODE = "colorMode"
        private const val KEY_APP_MODE = "appMode"

        private const val TEMP_FILE_PREFIX = ".ozero-preferences-"
        private const val TEMP_FILE_SUFFIX = ".tmp"
    }
}

private const val MAX_FILE_SIZE_BYTES = 16 * 1024L

private const val LEGACY_PREFERENCES_NODE = "ru/ozero/desktop"
private const val LEGACY_APP_MODE_KEY = "app_mode"

private fun clearLegacySetupMarker() {
    runCatching {
        Preferences.userRoot().node(LEGACY_PREFERENCES_NODE).apply {
            remove(LEGACY_APP_MODE_KEY)
            flush()
        }
    }
}

package ru.ozero.app.vpn

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.enginesingbox.SingboxEngine
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import ru.ozero.singboxfmt.filterSingboxAutomaticProfilesByGroup
import ru.ozero.enginesingbox.prioritizeSingboxAutoProfiles
import ru.ozero.singboxconfig.BeanSupportDecision
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxconfig.PersistedProfileRecovery
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxconfig.RecoveryResult
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.ManualProfileBean
import ru.ozero.singboxroom.entity.ProxyChainStep
import ru.ozero.singboxroom.entity.ProxyProfile
import java.security.MessageDigest

internal data class SingboxRuntimeFingerprint(
    val selectedProfileId: Long?,
    val selectedProfile: RuntimeProfilePayload?,
    val autoSelectProfiles: List<RuntimeProfilePayload>,
    val chainProfiles: List<RuntimeChainPayload>,
    val dnsServers: List<String>,
    val ipv6Enabled: Boolean,
    val autoGroupId: Long? = null,
    val autoExcludedCountries: Set<String> = emptySet(),
    val autoExcludedCountriesByGroup: Map<Long, Set<String>> = emptyMap(),
)

internal data class RuntimeProfilePayload(
    val id: Long?,
    val protocolType: Int?,
    val beanPayload: List<Byte>,
)

internal data class RuntimeChainPayload(
    val profileId: Long,
    val profile: RuntimeProfilePayload?,
)

internal fun singboxRuntimeFingerprint(
    prefs: Preferences,
    profiles: List<ProxyProfile>,
    chainSteps: List<ProxyChainStep>,
    autoProfiles: List<ProxyProfile> = profiles,
    ipv6Enabled: Boolean = false,
): SingboxRuntimeFingerprint {
    val selectedProfileId = prefs[SingboxProbeService.SELECTED_PROFILE_KEY]
    val profilesById = profiles.associateBy { it.id }
    val dnsServers = prefs[SINGBOX_DNS_SERVERS_KEY]?.toList()?.sorted().orEmpty()
    val selectedProfile = when (selectedProfileId) {
        null -> prefs[SingboxProbeService.BEAN_KEY]?.let { RuntimeProfilePayload(null, null, it.toList()) }
        SingboxEngine.SELECTED_AUTO -> null
        else -> profilesById[selectedProfileId]?.toRuntimePayload()
    }
    val autoGroupId = prefs[SINGBOX_AUTO_GROUP_KEY].takeIf { selectedProfileId == SingboxEngine.SELECTED_AUTO }
    val excludedCountries = autoGroupId?.let { prefs[singboxExcludedCountriesKey(it)] }.orEmpty()
    val exclusionsByGroup = if (selectedProfileId == SingboxEngine.SELECTED_AUTO && autoGroupId == null) {
        profiles.filterNot(::isManualProtocol).map(ProxyProfile::groupId).distinct().associateWith {
            prefs[singboxExcludedCountriesKey(it)].orEmpty()
        }.filterValues { it.isNotEmpty() }
    } else {
        emptyMap()
    }
    val autoSelectProfiles = if (selectedProfileId == SingboxEngine.SELECTED_AUTO) {
        val candidates = if (autoGroupId == null && exclusionsByGroup.isEmpty()) {
            autoProfiles
        } else {
            filterSingboxAutomaticProfilesByGroup(
                profiles.filterNot(::isManualProtocol), autoGroupId,
                if (autoGroupId == null) exclusionsByGroup else mapOf(autoGroupId to excludedCountries),
                MAX_AUTO_SELECT_FINGERPRINT_SCAN, ProxyProfile::groupId, ProxyProfile::name,
            )
        }
        candidates
            .asSequence()
            .filterNot(::isManualProtocol)
            .take(MAX_AUTO_SELECT_FINGERPRINT_SCAN)
            .filter(::isSupportedRoutableProfile)
            .toList()
            .let { prioritizeSingboxAutoProfiles(it, MAX_AUTO_SELECT_FINGERPRINT_PROFILES) }
            .map(ProxyProfile::toRuntimePayload)
    } else {
        emptyList()
    }
    val chainProfiles = if (selectedProfileId == SingboxEngine.SELECTED_AUTO) {
        emptyList()
    } else {
        chainSteps
            .asSequence()
            .map { it.profileId }
            .filter { it != selectedProfileId }
            .map { id -> RuntimeChainPayload(id, profilesById[id]?.toRuntimePayload()) }
            .toList()
    }
    return SingboxRuntimeFingerprint(
        selectedProfileId = selectedProfileId,
        selectedProfile = selectedProfile,
        autoSelectProfiles = autoSelectProfiles,
        chainProfiles = chainProfiles,
        dnsServers = dnsServers,
        ipv6Enabled = ipv6Enabled,
        autoGroupId = autoGroupId,
        autoExcludedCountries = excludedCountries,
        autoExcludedCountriesByGroup = exclusionsByGroup,
    )
}

private fun ProxyProfile.toRuntimePayload(): RuntimeProfilePayload =
    RuntimeProfilePayload(id = id, protocolType = protocolType, beanPayload = runtimeBeanPayload())

internal fun ProxyProfile.runtimeBeanPayload(): List<Byte> =
    when (val recovered = PersistedProfileRecovery.recover(beanBlob, protocolType)) {
        is RecoveryResult.Success -> runCatching {
            val manual = recovered.bean as? ManualProfileBean
            if (manual != null) {
                // Recovery created a fresh bean. Ignore label edits and retain only a digest.
                manual.name = ""
                return@runCatching MessageDigest.getInstance("SHA-256")
                    .digest(KryoSerializer.serialize(manual)).toList()
            }
            ConfigBuilder.buildSingboxConfigFromCanonical(
                ConfigBuilder.canonicalBean(recovered.bean),
                dnsServers = emptyList(),
                ipv6Enabled = false,
            ).encodeToByteArray().toList()
        }.getOrElse { beanBlob.toList() }
        is RecoveryResult.Failure -> beanBlob.toList()
    }

private val SINGBOX_DNS_SERVERS_KEY = stringSetPreferencesKey("singbox_dns_servers")

private const val MAX_AUTO_SELECT_FINGERPRINT_SCAN = 2_000
private const val MAX_AUTO_SELECT_FINGERPRINT_PROFILES = 50

private fun isManualProtocol(profile: ProxyProfile): Boolean =
    profile.protocolType == PersistedProtocol.LOCAL_PROXY.id ||
        profile.protocolType == PersistedProtocol.ENTERPRISE_VPN.id

private fun isSupportedRoutableProfile(profile: ProxyProfile): Boolean =
    (PersistedProfileRecovery.recover(profile.beanBlob, profile.protocolType) as? RecoveryResult.Success)
        ?.bean
        ?.let { it !is ManualProfileBean && ConfigBuilder.supportDecision(it) is BeanSupportDecision.Supported }
        ?: false

internal suspend fun singboxRuntimeFingerprint(
    prefs: Preferences,
    profiles: List<ProxyProfile>,
    chainSteps: List<ProxyChainStep>,
    resolveProfileById: suspend (Long) -> ProxyProfile?,
    autoProfiles: List<ProxyProfile> = profiles,
    ipv6Enabled: Boolean = false,
): SingboxRuntimeFingerprint? {
    val selectedProfileId = prefs[SingboxProbeService.SELECTED_PROFILE_KEY]
    if (selectedProfileId == SingboxEngine.SELECTED_AUTO) {
        return singboxRuntimeFingerprint(prefs, profiles, chainSteps, autoProfiles, ipv6Enabled)
    }
    val profilesById = profiles.associateBy { it.id }
    val missingProfileIds = buildList {
        if (selectedProfileId != null && selectedProfileId !in profilesById) {
            add(selectedProfileId)
        }
        chainSteps
            .map { it.profileId }
            .filter { it !in profilesById && it != selectedProfileId }
            .distinct()
            .forEach(::add)
    }
    if (missingProfileIds.isEmpty()) {
        return singboxRuntimeFingerprint(prefs, profiles, chainSteps, autoProfiles, ipv6Enabled)
    }
    val resolvedProfiles = profiles + buildList {
        missingProfileIds.forEach { profileId ->
            resolveProfileById(profileId)?.let(::add)
        }
    }
    val fingerprint = singboxRuntimeFingerprint(prefs, resolvedProfiles, chainSteps, autoProfiles, ipv6Enabled)
    val hasIncompleteSelection = selectedProfileId != null && fingerprint.selectedProfile == null
    val hasIncompleteChain = fingerprint.chainProfiles.any { it.profile == null }
    val pinnedMissing = hasIncompleteSelection &&
        selectedProfileId != null &&
        prefs[ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY] == selectedProfileId
    return fingerprint.takeUnless { (hasIncompleteSelection || hasIncompleteChain) && !pinnedMissing }
}

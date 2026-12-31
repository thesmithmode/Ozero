package ru.ozero.enginesingbox

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import kotlinx.coroutines.flow.first
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginesingbox.SingboxEngine.Companion.MAX_AUTO_PROFILE_SCAN
import ru.ozero.enginesingbox.SingboxEngine.Companion.PROTOCOL_AUTO_SELECT
import ru.ozero.enginesingbox.SingboxEngine.Companion.SELECTED_AUTO
import ru.ozero.enginesingbox.SingboxEngine.Companion.SINGBOX_DNS_SERVERS_KEY
import ru.ozero.singboxconfig.BeanSupportDecision
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxconfig.PersistedProfileRecovery
import ru.ozero.singboxconfig.RecoveryResult
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.ManualProfileBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.filterSingboxAutomaticProfilesByGroup
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyProfile

private const val TAG = "SingboxEngine"
private const val STORAGE_SNAPSHOT_MAX_ATTEMPTS = 8
internal const val MAX_AUTO_SELECT_OUTBOUNDS = 50
internal const val MAX_AUTO_SELECT_BLOB_BYTES = 64 * 1024
private val BEAN_KEY = byteArrayPreferencesKey("singbox_vless_bean")
private val SELECTED_PROFILE_KEY = longPreferencesKey("singbox_selected_profile_id")

internal class SingboxProfileStore(
    private val dataStore: DataStore<Preferences>,
    private val profileDao: ProxyProfileDao,
    private val proxyChainDao: ProxyChainDao,
    private val candidateMemory: SingboxCandidateMemory?,
) {
    suspend fun loadStorageSnapshot(ipv6Enabled: Boolean): SingboxStorageSnapshot? {
        for (attempt in 0 until STORAGE_SNAPSHOT_MAX_ATTEMPTS) {
            val initialPrefs = dataStore.data.first()
            val selectedProfileId = initialPrefs[SELECTED_PROFILE_KEY]
            val pinned = initialPrefs[SINGBOX_PINNED_PROFILE_KEY]
            if (pinned != null && pinned != selectedProfileId) return null
            val initialChainIds = if (selectedProfileId == SELECTED_AUTO) {
                emptyList()
            } else {
                proxyChainDao.getAll().map { it.profileId }
            }
            val requestedIds = buildSet {
                selectedProfileId?.takeIf { it != SELECTED_AUTO }?.let(::add)
                addAll(initialChainIds)
            }
            val profiles = if (selectedProfileId == SELECTED_AUTO) {
                loadAutomaticCandidates(initialPrefs)
            } else {
                requestedIds.mapNotNull { profileDao.getById(it) }
            }
            val finalChainIds = if (selectedProfileId == SELECTED_AUTO) {
                emptyList()
            } else {
                proxyChainDao.getAll().map { it.profileId }
            }
            val finalPrefs = dataStore.data.first()
            val confirmedProfiles = if (selectedProfileId == SELECTED_AUTO) {
                loadAutomaticCandidates(initialPrefs)
            } else {
                requestedIds.mapNotNull { profileDao.getById(it) }
            }
            val changedDuringRead =
                initialPrefs != finalPrefs ||
                    initialChainIds != finalChainIds ||
                    !profiles.sameRuntimeInputs(confirmedProfiles)
            if (changedDuringRead) {
                if (attempt < STORAGE_SNAPSHOT_MAX_ATTEMPTS - 1) continue
                PersistentLoggers.warn(
                    TAG,
                    "operation=loadStorageSnapshot stableCategory=convergence attempts=$STORAGE_SNAPSHOT_MAX_ATTEMPTS",
                )
                return null
            }
            if (pinned != null) {
                // Room can commit a refresh before its DataStore reconciliation has run.
                if (!initialPrefs.matchesSingboxPin(profiles.firstOrNull { it.id == pinned })) return null
            }
            return snapshot(initialPrefs, selectedProfileId, profiles, initialChainIds, ipv6Enabled)
        }
        return null
    }

    private suspend fun snapshot(
        initialPrefs: Preferences,
        selectedProfileId: Long?,
        profiles: List<ProxyProfile>,
        initialChainIds: List<Long>,
        ipv6Enabled: Boolean,
    ): SingboxStorageSnapshot {
        val orderedProfiles = if (selectedProfileId == SELECTED_AUTO) {
            candidateMemory?.prioritize(profiles, Int.MAX_VALUE, ipv6Enabled) ?: profiles
        } else {
            profiles
        }
        val migratedProfiles = orderedProfiles.map { profile -> migrateProfileBlob(profile) }
        return SingboxStorageSnapshot(
            selectedProfileId = selectedProfileId,
            savedBlob = initialPrefs[BEAN_KEY],
            dnsServers = initialPrefs[SINGBOX_DNS_SERVERS_KEY]?.toList()?.ifEmpty { null }
                ?: EngineConfig.Singbox.DEFAULT_DNS_SERVERS,
            profilesById = migratedProfiles.associateBy { it.id },
            autoProfiles = if (selectedProfileId == SELECTED_AUTO) {
                autoSelectProfileWindow(migratedProfiles)
            } else {
                emptyList()
            },
            chainProfileIds = initialChainIds,
        )
    }

    private suspend fun loadAutomaticCandidates(prefs: Preferences): List<ProxyProfile> {
        val group = prefs[SINGBOX_AUTO_GROUP_KEY]
        val hasExclusions = prefs.asMap().any { (key, value) ->
            key.name.startsWith("singbox_auto_excluded_countries_") && value is Set<*> && value.isNotEmpty()
        }
        if (group == null && !hasExclusions) return profileDao.getAutoCandidatesFlow(MAX_AUTO_PROFILE_SCAN).first()
        val profiles = if (group == null) {
            profileDao.getAllFlow().first()
        } else {
            profileDao.getByGroupIdFlow(group).first()
        }
        val exclusions = profiles.map(ProxyProfile::groupId).distinct().associateWith {
            prefs[singboxExcludedCountriesKey(it)].orEmpty()
        }
        return filterSingboxAutomaticProfilesByGroup(
            profiles.filterNot { isManualProtocol(it.protocolType) },
            group, exclusions, MAX_AUTO_PROFILE_SCAN, ProxyProfile::groupId, ProxyProfile::name,
        )
    }

    private fun List<ProxyProfile>.sameRuntimeInputs(other: List<ProxyProfile>): Boolean =
        size == other.size &&
            zip(other).all { (left, right) ->
                left.id == right.id &&
                    left.groupId == right.groupId &&
                    left.protocolType == right.protocolType &&
                    left.beanBlob.contentEquals(right.beanBlob)
            }

    private fun autoSelectProfileWindow(profiles: List<ProxyProfile>): List<ProxyProfile> {
        val selected = ArrayList<ProxyProfile>(MAX_AUTO_SELECT_OUTBOUNDS)
        val rejected = mutableMapOf<ProfileInputStage, Int>()
        val groupsByConfig = mutableMapOf<String, Long>()
        val automaticProfiles = profiles.filterNot { isManualProtocol(it.protocolType) }
        for (profile in prioritizeSingboxAutoProfiles(automaticProfiles, MAX_AUTO_PROFILE_SCAN)) {
            val (rejectionStage, configKey) = autoProfileAdmission(profile)
            if (rejectionStage == null) {
                val firstGroup = configKey?.let { groupsByConfig.putIfAbsent(it, profile.groupId) }
                if (firstGroup != null && firstGroup != profile.groupId) continue
                selected += profile
            } else {
                rejected[rejectionStage] = rejected.getOrDefault(rejectionStage, 0) + 1
            }
            if (selected.size == MAX_AUTO_SELECT_OUTBOUNDS) break
        }
        if (rejected.isNotEmpty()) {
            val rejectionSummary = rejected.toSortedMap().entries.joinToString { entry ->
                "${entry.key}=${entry.value}"
            }
            PersistentLoggers.warn(
                TAG,
                "auto-select skipped profiles=$rejectionSummary",
            )
        }
        return selected
    }

    private fun autoProfileAdmission(profile: ProxyProfile): Pair<ProfileInputStage?, String?> {
        if (profile.beanBlob.size > MAX_AUTO_SELECT_BLOB_BYTES) return ProfileInputStage.SIZE to null
        val bean = (PersistedProfileRecovery.recover(profile.beanBlob, profile.protocolType) as? RecoveryResult.Success)
            ?.bean ?: return ProfileInputStage.DESERIALIZATION to null
        if (bean is ManualProfileBean) return ProfileInputStage.VALIDATION to null
        val canonical = runCatching { ConfigBuilder.canonicalBean(bean) }
            .getOrElse { return ProfileInputStage.CANONICALIZATION to null }
        return when (ConfigBuilder.supportDecisionCanonical(canonical)) {
            BeanSupportDecision.Supported -> null to runCatching {
                ConfigBuilder.buildSingboxConfigFromCanonical(canonical)
            }.getOrNull()
            is BeanSupportDecision.Unsupported -> ProfileInputStage.VALIDATION to null
        }
    }

    private suspend fun migrateProfileBlob(profile: ProxyProfile): ProxyProfile {
        val recovered = PersistedProfileRecovery.recover(profile.beanBlob, profile.protocolType)
            as? RecoveryResult.Success
            ?: return profile
        return profile.copy(beanBlob = KryoSerializer.serialize(recovered.bean))
    }
}

internal data class SingboxStorageSnapshot(
    val selectedProfileId: Long?,
    val savedBlob: ByteArray?,
    val dnsServers: List<String>,
    val profilesById: Map<Long, ProxyProfile>,
    val autoProfiles: List<ProxyProfile>,
    val chainProfileIds: List<Long>,
) {
    fun buildManualConfig(settings: SettingsModel?): EngineConfig.Singbox? {
        val ipv6Enabled = settings?.ipv6Enabled ?: false
        if (selectedProfileId == SELECTED_AUTO) {
            val profiles = autoProfiles
            if (profiles.isEmpty()) return null
            return EngineConfig.Singbox(
                beanBlob = ByteArray(0),
                protocolType = PROTOCOL_AUTO_SELECT,
                profileId = SELECTED_AUTO,
                autoSelectBeanBlobs = profiles.map { it.beanBlob },
                autoSelectProfileIds = profiles.map { it.id },
                dnsServers = dnsServers,
                ipv6Enabled = ipv6Enabled,
                routingConfigJson = settings?.routingConfigJson,
            )
        }
        val selectedProfile = selectedProfileId
            ?.takeIf { it != SELECTED_AUTO }
            ?.let(profilesById::get)
        val selectedBlob = selectedProfile?.beanBlob
        val savedRecovery = savedBlob
            ?.takeIf { selectedBlob == null && selectedProfileId == null }
            ?.let(::recoverPersistedProfileWithoutProtocol)
        if (savedRecovery?.bean is ManualProfileBean) return null
        val blob = selectedBlob ?: savedRecovery?.let { KryoSerializer.serialize(it.bean) } ?: return null
        val type = selectedProfile?.protocolType ?: savedRecovery?.let { protocolTypeOf(it.bean) }
            ?: run {
                PersistentLoggers.warn(
                    TAG,
                    "singbox manual config rejected profileId=${selectedProfileId ?: "unknown"} " +
                        "category=DESERIALIZATION",
                )
                return null
            }
        if (isManualProtocol(type) && !allowsManualProfile(settings, selectedProfile)) return null
        val wrapperIds = chainProfileIds.filter { it != selectedProfileId }
        val chainProfiles = wrapperIds.map { id ->
            id to profilesById[id]
        }
        return EngineConfig.Singbox(
            beanBlob = blob,
            protocolType = type,
            profileId = selectedProfileId,
            chainBeanBlobs = chainProfiles.map { (_, profile) -> profile?.beanBlob ?: ByteArray(0) },
            chainProfileIds = wrapperIds,
            missingChainProfileIds = chainProfiles
                .filter { (_, profile) -> profile == null }
                .map { it.first }
                .toSet(),
            dnsServers = dnsServers,
            ipv6Enabled = ipv6Enabled,
            routingConfigJson = settings?.routingConfigJson,
        )
    }

    private fun allowsManualProfile(settings: SettingsModel?, selectedProfile: ProxyProfile?): Boolean =
        settings != null &&
            settings.manualEngine == EngineId.SINGBOX &&
            !settings.singboxUseByeDpiUpstream &&
            selectedProfile != null &&
            chainProfileIds.isEmpty() &&
            settings.routingConfigJson == null

    private fun protocolTypeOf(bean: AbstractBean): Int? =
        PersistedProtocol.entries.singleOrNull { it.matches(bean) }?.id

    private fun recoverPersistedProfileWithoutProtocol(blob: ByteArray): RecoveryResult.Success? =
        PersistedProtocol.entries
            .mapNotNull { PersistedProfileRecovery.recover(blob, it) as? RecoveryResult.Success }
            .singleOrNull()
}

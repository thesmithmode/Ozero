package ru.ozero.app.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.room.withTransaction
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.corebackup.AppBackupSerializer
import ru.ozero.corebackup.BackupSingbox
import ru.ozero.corebackup.SingboxBackupProvider
import ru.ozero.enginesingbox.SingboxPrefs
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import ru.ozero.singboxconfig.PersistedProfileRecovery
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.PortableProfileJson
import ru.ozero.singboxfmt.StandardV2RayBean
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.RestoreCommit
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.RawUpdater
import ru.ozero.singboxsubscription.isSupportedSubscriptionUrl
import java.io.IOException
import java.util.UUID
import javax.inject.Inject

class SingboxBackupStore @Inject constructor(
    private val db: SingboxDatabase,
    @SingboxPrefs private val prefs: DataStore<Preferences>,
    @ApplicationContext private val context: Context,
) : SingboxBackupProvider {
    private val groupDao get() = db.subscriptionGroupDao()
    private val profileDao get() = db.proxyProfileDao()
    private val chainDao get() = db.proxyChainDao()

    override suspend fun export(): BackupSingbox? {
        // Initialize startup migrations outside the Room transaction: recovery may need its own reader.
        prefs.data.first()
        return db.withTransaction { exportCommitted(prefs.data.first()) }
    }

    private suspend fun exportCommitted(current: Preferences): BackupSingbox? {
        val selected = current[SingboxProbeService.SELECTED_PROFILE_KEY]
        val groups = groupDao.getAll()
        val legacy = current[SingboxProbeService.BEAN_KEY]?.takeIf { selected == null }
        val autoGroup = current[SINGBOX_AUTO_GROUP_KEY]
        val pinned = current[SINGBOX_PINNED_PROFILE_KEY]
        val hasSelection = selected != null || legacy != null
        val hasAutoPolicy = autoGroup != null || pinned != null
        if (groups.isEmpty() && !hasSelection && !hasAutoPolicy) return null
        val groupArray = JSONArray()
        var profileBytes = 0L
        val ids = mutableSetOf<Long>()
        for (group in groups) {
            val rows = JSONArray()
            for (profile in profileDao.getByGroupId(group.id)) {
                ids.add(profile.id)
                val portable = encodeTrustedProfile(profile.beanBlob, profile.protocolType)
                profileBytes += portable.toString().toByteArray(Charsets.UTF_8).size
                require(profileBytes <= AppBackupSerializer.MAX_BACKUP_BYTES) { "Sing-box backup is too large" }
                rows.put(
                    JSONObject().put("id", profile.id).put("name", profile.name)
                        .put("profile", portable),
                )
            }
            groupArray.put(
                JSONObject().put("id", group.id).put("name", group.name).put("url", group.subscriptionUrl)
                    .put("builtIn", group.isBuiltin).put("autoUpdate", group.autoUpdate)
                    .put("delay", group.autoUpdateDelay).put("whenConnected", group.updateWhenConnectedOnly)
                    .put("profiles", rows),
            )
        }
        val chain = chainDao.getAll().map { it.profileId }
        require(chain.all { it in ids } && (selected == null || selected == -1L || selected in ids)) {
            "Sing-box selection or chain no longer matches the saved profiles"
        }
        val result = JSONObject().put("groups", groupArray).put("chain", JSONArray(chain))
        require((autoGroup == null || groups.any { it.id == autoGroup }) && (pinned == null || pinned in ids)) {
            "Sing-box automatic selection no longer matches saved profiles"
        }
        autoGroup?.let { result.put("autoGroup", it) }
        pinned?.let { result.put("pinnedProfile", it) }
        val excluded = JSONObject()
        groups.forEach { group ->
            current[singboxExcludedCountriesKey(group.id)]?.takeIf { it.isNotEmpty() }?.let {
                excluded.put(group.id.toString(), JSONArray(it.sorted()))
            }
        }
        result.put("autoExcludedCountries", excluded)
        selected?.let { result.put("selected", it) }
        legacy?.let { result.put("standalone", encodeTrustedProfile(it)) }
        return BackupSingbox(result.toString())
    }

    override suspend fun restore(data: BackupSingbox) {
        val snapshot = withContext(Dispatchers.Default) { SingboxBackupSnapshot.parse(data.json) }
        val trustedBuiltins = withContext(Dispatchers.IO) { bundledSingboxGroups(context).map { it.url }.toSet() }
        prefs.data.first()
        val token = UUID.randomUUID().toString()
        var staged = false
        try {
            db.withTransaction {
                val mapping = mutableMapOf<Long, Long>()
                val groupMapping = mutableMapOf<Long, Long>()
                val oldGroups = groupDao.getAll()
                oldGroups.forEach { groupDao.delete(it) }
                for ((order, group) in snapshot.groups.withIndex()) {
                    val restored = group.settings.copy(
                        userOrder = order,
                        isBuiltin = group.settings.isBuiltin && group.settings.subscriptionUrl in trustedBuiltins,
                    )
                    val groupId = groupDao.insert(restored)
                    group.id?.let { groupMapping[it] = groupId }
                    for (profile in group.profiles) {
                        mapping[profile.id] = profileDao.insert(profile.row.copy(groupId = groupId))
                    }
                }
                chainDao.replace(snapshot.chain.map { mapping.getValue(it) })
                val picked = snapshot.selected
                val newId = picked?.let { if (it == -1L) it else mapping.getValue(it) }
                val blob = if (newId != null && newId > 0) {
                    requireNotNull(profileDao.getById(newId)).beanBlob
                } else {
                    snapshot.standalone
                }
                val next = RestoredSelection(newId, blob)
                val policy = RestoredAutoPolicy(
                    snapshot.autoGroup?.let(groupMapping::getValue),
                    snapshot.pinned?.let(mapping::getValue),
                    snapshot.excluded.mapKeys { (id, _) -> groupMapping.getValue(id) },
                )
                db.restoreCommitDao().record(RestoreCommit(token))
                prefs.edit { values ->
                    staged = true
                    SingboxRestoreRecovery.stage(values, token, next, policy)
                }
            }
        } catch (failure: Exception) {
            if (staged) {
                withContext(NonCancellable) {
                    try {
                        // A cancellation can be reported after Room commits; ask the durable owner.
                        val committed = db.restoreCommitDao().latest() == token
                        prefs.edit { SingboxRestoreRecovery.finish(it, token, committed) }
                    } catch (rollbackFailure: Exception) {
                        failure.addSuppressed(rollbackFailure)
                    }
                }
            }
            throw failure
        }
        // Both stores are committed. If journal housekeeping fails, startup will finish it.
        try {
            prefs.edit { SingboxRestoreRecovery.finish(it, token, committed = true) }
        } catch (_: IOException) {
            // The committed selection is already current.
        }
    }

    private fun encodeTrustedProfile(bytes: ByteArray, expectedType: Int? = null): JSONObject {
        // Only our local store uses the legacy binary reader; external archives contain scalar JSON.
        val bean = if (expectedType == null) {
            KryoSerializer.deserialize<AbstractBean>(bytes)
        } else {
            val direct = runCatching { KryoSerializer.deserialize<AbstractBean>(bytes) }.getOrNull()
            if (direct != null && RawUpdater.protocolTypeOf(direct) == expectedType) {
                direct
            } else {
                requireNotNull(PersistedProfileRecovery.recoverIdentity(bytes, expectedType)) {
                    "Saved sing-box profile does not match its declared protocol"
                }
            }
        }
        return PortableProfileJson.encode(bean)
    }
}

private class ImportedRow(val id: Long, val row: ProxyProfile)
private class ImportedGroup(val id: Long?, val settings: SubscriptionGroup, val profiles: List<ImportedRow>)

private class SingboxBackupSnapshot(
    val groups: List<ImportedGroup>,
    val chain: List<Long>,
    val selected: Long?,
    val standalone: ByteArray?,
    val autoGroup: Long?,
    val pinned: Long?,
    val excluded: Map<Long, Set<String>>,
) {
    companion object {
        fun parse(text: String): SingboxBackupSnapshot {
            require(text.toByteArray(Charsets.UTF_8).size <= AppBackupSerializer.MAX_BACKUP_BYTES) {
                "Sing-box backup is too large"
            }
            val root = JSONObject(text)
            val ids = mutableSetOf<Long>()
            val gs = root.getJSONArray("groups")
            val groups = (0 until gs.length()).map { parseGroup(gs.getJSONObject(it), ids) }
            val groupIds = groups.mapNotNull { it.id }
            require(groupIds.size == groupIds.distinct().size) { "Duplicate sing-box group reference" }
            val autoGroup = optionalId(root, "autoGroup")
            val pinned = optionalId(root, "pinnedProfile")
            val excludedObj = if (root.has("autoExcludedCountries")) {
                requireNotNull(root.optJSONObject("autoExcludedCountries")) { "Invalid sing-box exclusions" }
            } else {
                JSONObject()
            }
            val excluded = excludedObj.keys().asSequence().associate { key ->
                val group = key.toLongOrNull() ?: throw IllegalArgumentException("Invalid sing-box group reference")
                val countries = excludedObj.getJSONArray(key)
                group to (0 until countries.length()).map { countries.getString(it) }.toSet()
            }
            require(
                (autoGroup == null || autoGroup in groupIds) &&
                    (pinned == null || pinned in ids) &&
                    excluded.keys.all { it in groupIds } &&
                    excluded.values.flatten().all { it.matches(Regex("[A-Z]{2}")) },
            ) {
                "Invalid sing-box automatic policy"
            }
            val routes = root.getJSONArray("chain")
            val chain = (0 until routes.length()).map { id(routes.get(it)) }
            val selected = if (root.has("selected")) id(root.get("selected")) else null
            require(chain.all { it in ids } && (selected == null || selected == -1L || selected in ids)) {
                "Invalid sing-box selection or chain"
            }
            val standalone = if (root.has("standalone")) {
                require(selected == null) { "Conflicting sing-box selection" }
                KryoSerializer.serialize(decodeProfile(root.getJSONObject("standalone")))
            } else {
                null
            }
            return SingboxBackupSnapshot(groups, chain, selected, standalone, autoGroup, pinned, excluded)
        }

        private fun parseGroup(json: JSONObject, ids: MutableSet<Long>): ImportedGroup {
            val url = json.getString("url")
            require(url.isEmpty() || isSupportedSubscriptionUrl(url)) { "Invalid sing-box subscription URL" }
            // Per-site consent to refresh without certificate checks belongs to the old device.
            val settings = SubscriptionGroup(
                name = json.getString("name"),
                subscriptionUrl = url,
                isBuiltin = json.getBoolean("builtIn"),
                autoUpdate = json.getBoolean("autoUpdate") && url.isNotEmpty(),
                autoUpdateDelay = json.getInt("delay"),
                updateWhenConnectedOnly = json.getBoolean("whenConnected"),
            )
            val items = json.getJSONArray("profiles")
            val profiles = (0 until items.length()).map { order ->
                val item = items.getJSONObject(order)
                val oldId = id(item.get("id"))
                require(oldId > 0 && ids.add(oldId)) { "Invalid sing-box profile reference" }
                val bean = decodeProfile(item.getJSONObject("profile"))
                val row = ProxyProfile(
                    groupId = 0, name = item.getString("name"), beanBlob = KryoSerializer.serialize(bean),
                    protocolType = RawUpdater.protocolTypeOf(bean), userOrder = order,
                )
                ImportedRow(oldId, row)
            }
            val groupId = if (json.has("id")) id(json.get("id")) else null
            require(groupId == null || groupId > 0) { "Invalid sing-box group reference" }
            return ImportedGroup(groupId, settings, profiles)
        }

        private fun decodeProfile(obj: JSONObject): AbstractBean = PortableProfileJson.decode(obj).also {
            // Restored credentials do not authorize this device to disable peer verification.
            if (it is StandardV2RayBean) it.allowInsecure = false
        }

        private fun optionalId(json: JSONObject, key: String): Long? =
            if (json.has(key) && !json.isNull(key)) id(json.get(key)) else null

        private fun id(value: Any): Long = when (value) {
            is Long -> value
            is Int -> value.toLong()
            else -> throw IllegalArgumentException("Invalid sing-box profile reference")
        }
    }
}

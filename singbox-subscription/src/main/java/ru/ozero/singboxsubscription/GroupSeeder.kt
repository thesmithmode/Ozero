package ru.ozero.singboxsubscription

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.ozero.singboxfmt.BuiltinSubscriptionPolicy
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.SubscriptionGroup

interface PresetSeedHistory {
    fun keyFor(url: String): String?
    suspend fun keys(): Set<String>
    suspend fun remember(key: String)
}

class GroupSeeder(
    private val dao: SubscriptionGroupDao,
    private val history: PresetSeedHistory? = null,
    private val onStaleBuiltinProfilesDeleted: suspend (List<Long>) -> Unit = {},
) {
    private val mutex = Mutex()

    data class PresetGroup(val name: String, val url: String)

    suspend fun seedPresets(presets: List<PresetGroup>) = seed(presets, automatic = false)

    suspend fun seedPresetsAutomatically(presets: List<PresetGroup>) = seed(presets, automatic = true)

    suspend fun deleteGroup(group: SubscriptionGroup, beforeDelete: suspend () -> Unit) {
        val records = history ?: return deleteCurrent(group, beforeDelete)
        val key = records.keyFor(group.subscriptionUrl) ?: return deleteCurrent(group, beforeDelete)
        mutex.withLock {
            deleteCurrent(group) {
                if (key !in records.keys()) records.remember(key)
                beforeDelete()
            }
        }
    }

    private suspend fun deleteCurrent(group: SubscriptionGroup, beforeDelete: suspend () -> Unit) {
        val current = dao.getById(group.id) ?: return
        if (current.subscriptionUrl != group.subscriptionUrl || current.isBuiltin != group.isBuiltin) return
        beforeDelete()
        dao.delete(current)
    }

    private suspend fun seed(presets: List<PresetGroup>, automatic: Boolean) = mutex.withLock {
        val catalog = presets.map { it.url }
        val knownKeys = history?.keys().orEmpty().toMutableSet()
        val allowed = BuiltinSubscriptionPolicy.missing(catalog, emptyList(), knownKeys, automatic)
            .toSet()
        val activePresetUrls = presets.mapTo(mutableSetOf()) { it.url }
        dao.getBuiltins()
            .filterNot { group -> group.subscriptionUrl in activePresetUrls }
            .forEach { group ->
                val profileIds = dao.getProfileIdsByGroupId(group.id)
                dao.deleteBuiltinGroupWithProfiles(group)
                if (profileIds.isNotEmpty()) onStaleBuiltinProfilesDeleted(profileIds)
            }

        val seenUrls = mutableSetOf<String>()
        presets.forEachIndexed { index, preset ->
            if (!seenUrls.add(preset.url)) {
                return@forEachIndexed
            }
            val existing = dao.getByUrl(preset.url)
            if (existing == null && preset.url.trim() in allowed) {
                dao.insert(
                    SubscriptionGroup(
                        name = preset.name,
                        subscriptionUrl = preset.url,
                        isBuiltin = true,
                        autoUpdate = true,
                        userOrder = index,
                    ),
                )
            } else if (existing?.isBuiltin == true) {
                val synced = existing.copy(
                    name = preset.name,
                    userOrder = index,
                )
                if (synced != existing) dao.update(synced)
            }
            if (existing != null || preset.url.trim() in allowed) {
                BuiltinSubscriptionPolicy.key(preset.url, catalog)?.let { key ->
                    if (key !in knownKeys && history != null) {
                        history.remember(key)
                        knownKeys.add(key)
                    }
                }
            }
        }
    }
}

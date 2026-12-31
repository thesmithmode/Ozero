package ru.ozero.singboxsubscription

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.ozero.singboxfmt.BuiltinSubscriptionPolicy
import ru.ozero.singboxfmt.BuiltinSubscriptionIdentity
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
    private val installer: BundledProfileInstaller? = null,
    private val onStaleBuiltinDeleted: suspend (groupId: Long, profileIds: List<Long>) -> Unit = { _, _ -> },
) {
    private val mutex = Mutex()

    data class PresetGroup(
        val name: String, val url: String, val provider: String = "", val id: String = "",
        val previousUrls: List<String> = emptyList(),
    )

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
        if (current.isBuiltin != group.isBuiltin) return
        if (current.subscriptionUrl != group.subscriptionUrl) {
            val oldKey = history?.keyFor(group.subscriptionUrl)
            val currentKey = history?.keyFor(current.subscriptionUrl)
            if (!current.isBuiltin || oldKey == null) return
            if (!oldKey.startsWith("builtin:") || oldKey != currentKey) return
        }
        beforeDelete()
        dao.delete(current)
    }

    private suspend fun seed(presets: List<PresetGroup>, automatic: Boolean) = mutex.withLock {
        val catalog = presets.map { it.url }
        val identities = presets.filter { it.provider.isNotEmpty() && it.id.isNotEmpty() }
            .map { BuiltinSubscriptionIdentity.Preset(it.provider, it.id, it.url, it.previousUrls) }
        identities.forEach { BuiltinSubscriptionIdentity.find(it.url, identities) }
        val knownKeys = history?.keys().orEmpty().toMutableSet()
        val allowed = BuiltinSubscriptionPolicy.missing(catalog, emptyList(), knownKeys, automatic)
            .toSet()
        // A bundled list has no freshness or revocation proof. Startup must not discard
        // groups retained from a newer accepted catalogue.
        if (!automatic) deleteStaleBuiltins(presets)

        val seenUrls = mutableSetOf<String>()
        presets.forEachIndexed { index, preset ->
            if (seenUrls.add(preset.url)) seedPreset(preset, index, catalog, allowed, knownKeys, automatic)
        }
    }

    private suspend fun deleteStaleBuiltins(presets: List<PresetGroup>) {
        val activePresetUrls = presets.flatMapTo(mutableSetOf()) { listOf(it.url) + it.previousUrls }
        dao.getBuiltins()
            .filterNot { group -> group.subscriptionUrl in activePresetUrls }
            .forEach { group ->
                val profileIds = dao.deleteBuiltinGroupWithProfiles(group) ?: return@forEach
                onStaleBuiltinDeleted(group.id, profileIds)
            }
    }

    private suspend fun seedPreset(
        preset: PresetGroup,
        index: Int,
        catalog: List<String>,
        allowed: Set<String>,
        knownKeys: MutableSet<String>,
        automatic: Boolean,
    ) {
        val current = dao.getByUrl(preset.url)
        val previousGroups = preset.previousUrls.mapNotNull { dao.getByUrl(it) }
        val (resolved, migrated) = migratePrevious(preset, current, previousGroups)
        var existing = resolved
        val eligible = preset.url.trim() in allowed &&
            (!automatic || history?.keyFor(preset.url) !in knownKeys)
        var inserted = false
        if (existing == null && previousGroups.isEmpty() && eligible) {
            inserted = insertPreset(preset, index, automatic)
            if (!inserted) existing = dao.getByUrl(preset.url)
        } else if (existing?.isBuiltin == true) {
            syncBuiltin(existing, preset, index, migrated, automatic)
        }
        if (existing != null || inserted) rememberPreset(preset.url, catalog, knownKeys)
    }

    private suspend fun syncBuiltin(
        group: SubscriptionGroup, preset: PresetGroup, index: Int, migrated: Boolean, automatic: Boolean,
    ) {
        if (automatic) installer?.fillEmpty(dao, group, preset.provider, preset.id)
        if (!migrated && (group.name != preset.name || group.userOrder != index)) {
            dao.updateBuiltinPresentation(group.id, group.subscriptionUrl, preset.name, index)
        }
    }

    private suspend fun insertPreset(preset: PresetGroup, index: Int, automatic: Boolean): Boolean {
        val group = SubscriptionGroup(
            name = preset.name, subscriptionUrl = preset.url, isBuiltin = true, autoUpdate = true, userOrder = index,
        )
        return if (automatic && installer != null) {
            installer.insert(dao, group, preset.provider, preset.id)
        } else {
            dao.insertBuiltinIfAbsent(group) != null
        }
    }

    private suspend fun migratePrevious(
        preset: PresetGroup,
        current: SubscriptionGroup?,
        previousGroups: List<SubscriptionGroup>,
    ): Pair<SubscriptionGroup?, Boolean> {
        if (current != null || previousGroups.size != 1) return current to false
        val old = previousGroups.single()
        if (!old.isBuiltin || old.refreshGeneration == Long.MAX_VALUE) return current to false
        if (dao.migrateBuiltinUrl(old.id, old.subscriptionUrl, preset.url, old.refreshGeneration) != 1) {
            return current to false
        }
        return dao.getById(old.id) to true
    }

    private suspend fun rememberPreset(url: String, catalog: List<String>, knownKeys: MutableSet<String>) {
        val key = history?.keyFor(url) ?: BuiltinSubscriptionPolicy.key(url, catalog)
        if (key != null && key !in knownKeys && history != null) {
            history.remember(key)
            knownKeys.add(key)
        }
    }
}

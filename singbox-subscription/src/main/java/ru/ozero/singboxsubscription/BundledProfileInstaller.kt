package ru.ozero.singboxsubscription

import androidx.room.withTransaction
import ru.ozero.singboxfmt.BundledSubscriptionProfiles
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup

class BundledProfileInstaller(
    private val database: SingboxDatabase,
    private val profiles: ProxyProfileDao,
    private val starters: BundledSubscriptionProfiles = BundledSubscriptionProfiles.bundled,
) {
    internal suspend fun insert(
        groups: SubscriptionGroupDao, group: SubscriptionGroup, provider: String, id: String,
    ): Boolean {
        val rows = parse(group, provider, id)
        if (rows.isEmpty()) return groups.insertBuiltinIfAbsent(group) != null
        // Use the injected DAOs for protected writes, and Room only for the transaction.
        return database.withTransaction {
            val groupId = groups.insertBuiltinIfAbsent(group.copy(lastServerCount = rows.size))
                ?: return@withTransaction false
            profiles.insertAll(rows.map { it.copy(groupId = groupId) })
            true
        }
    }

    internal suspend fun fillEmpty(
        groups: SubscriptionGroupDao, group: SubscriptionGroup, provider: String, id: String,
    ) {
        if (group.refreshGeneration == Long.MAX_VALUE) return
        if (group.lastServerCount != 0 || group.lastUpdated != 0L || group.expiryDate != 0L) return
        val rows = parse(group, provider, id)
        if (rows.isEmpty()) return
        database.withTransaction {
            if (groups.getById(group.id) != group || groups.getProfileIdsByGroupId(group.id).isNotEmpty()) {
                return@withTransaction
            }
            // An in-flight download may already have skipped confirmation against an empty group.
            val generation = if (group.lastAttemptAt == 0L) group.refreshGeneration else group.refreshGeneration + 1
            groups.update(group.copy(lastServerCount = rows.size, refreshGeneration = generation))
            profiles.insertAll(rows)
        }
    }

    private fun parse(group: SubscriptionGroup, provider: String, id: String): List<ProxyProfile> {
        val body = starters.body(provider, id, group.subscriptionUrl) ?: return emptyList()
        return try {
            SubscriptionProfilePreparation(profiles) {}.parseProfiles(group.id, body, emptyList())
        } catch (_: SubscriptionNoProfilesException) {
            emptyList()
        }
    }
}

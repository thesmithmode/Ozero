package ru.ozero.app.di

import android.util.Base64
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.SubscriptionGroup

internal class SubscriptionUrlStorage(cipher: ProfileBlobCipher = KeystoreProfileBlobCipher) {
    private val blobs = ProfileBlobStorage(cipher)

    fun seal(url: String): String = if (url.isEmpty()) {
        url
    } else {
        PREFIX + Base64.encodeToString(blobs.seal(url.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    fun open(value: String): String {
        if (!isSealed(value)) return value
        val bytes = Base64.decode(value.removePrefix(PREFIX), Base64.NO_WRAP)
        require(blobs.isSealed(bytes)) { "Invalid protected subscription URL" }
        return blobs.open(bytes).toString(Charsets.UTF_8)
    }

    fun isSealed(value: String): Boolean = value.startsWith(PREFIX)

    private companion object {
        const val PREFIX = "ozero-url-1:"
    }
}

internal class ProtectedSubscriptionGroupDao(
    private val raw: SubscriptionGroupDao,
    cipher: ProfileBlobCipher = KeystoreProfileBlobCipher,
) : SubscriptionGroupDao by raw {
    private val urls = SubscriptionUrlStorage(cipher)
    private fun SubscriptionGroup.sealed() = copy(subscriptionUrl = urls.seal(subscriptionUrl))
    private fun SubscriptionGroup.opened() = copy(subscriptionUrl = urls.open(subscriptionUrl))
    private fun List<SubscriptionGroup>.opened() = map { it.opened() }
    private suspend fun hasUrl(url: String): Boolean = raw.getAll().any { urls.open(it.subscriptionUrl) == url }

    override suspend fun insert(group: SubscriptionGroup): Long = raw.insert(group.sealed())
    override suspend fun insertBuiltinIfAbsent(group: SubscriptionGroup): Long? =
        raw.insertBuiltinIfAbsentChecked(group.sealed()) {
            hasUrl(group.subscriptionUrl)
        }
    override suspend fun insertWithProfiles(group: SubscriptionGroup, insertProfiles: suspend (Long) -> Unit) =
        raw.insertWithProfiles(group.sealed(), insertProfiles)
    override suspend fun update(group: SubscriptionGroup) = raw.update(group.sealed())
    override suspend fun updateBuiltinPresentation(id: Long, expectedUrl: String, name: String, userOrder: Int) {
        val current = raw.getById(id) ?: return
        if (urls.open(current.subscriptionUrl) != expectedUrl) return
        raw.updateBuiltinPresentation(id, current.subscriptionUrl, name, userOrder)
    }
    override suspend fun migrateBuiltinUrl(id: Long, oldUrl: String, newUrl: String, generation: Long): Int {
        val current = raw.getById(id) ?: return 0
        if (urls.open(current.subscriptionUrl) != oldUrl) return 0
        return raw.migrateBuiltinUrlChecked(id, current.subscriptionUrl, urls.seal(newUrl), generation) {
            hasUrl(newUrl)
        }
    }
    override suspend fun deleteBuiltinGroupWithProfiles(group: SubscriptionGroup): List<Long>? {
        if (!group.isBuiltin) return null
        val current = raw.getById(group.id) ?: return null
        if (urls.open(current.subscriptionUrl) != group.subscriptionUrl) return null
        return raw.deleteBuiltinGroupWithProfiles(current)
    }
    override suspend fun getById(id: Long): SubscriptionGroup? = raw.getById(id)?.opened()
    override suspend fun getAll(): List<SubscriptionGroup> = raw.getAll().opened()
    override fun getAllFlow(): Flow<List<SubscriptionGroup>> = raw.getAllFlow().map { it.opened() }
    override suspend fun getAllForRefresh(): List<SubscriptionGroup> = raw.getAllForRefresh().opened()
    override suspend fun getBuiltins(): List<SubscriptionGroup> = raw.getBuiltins().opened()
    override suspend fun getByUrl(url: String): SubscriptionGroup? = getAll().firstOrNull { it.subscriptionUrl == url }
}

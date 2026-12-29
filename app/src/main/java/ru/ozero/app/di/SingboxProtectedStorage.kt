package ru.ozero.app.di

import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import ru.ozero.commoncrypto.AtRestSecrets
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyProfile

/** Ciphertext is local to this installation; callers and portable backups see the original bytes. */
internal interface ProfileBlobCipher {
    fun encrypt(bytes: ByteArray): ByteArray
    fun decrypt(bytes: ByteArray): ByteArray
}

internal object KeystoreProfileBlobCipher : ProfileBlobCipher {
    override fun encrypt(bytes: ByteArray): ByteArray = AtRestSecrets.cipher().encrypt(bytes)
    override fun decrypt(bytes: ByteArray): ByteArray = AtRestSecrets.cipher().decrypt(bytes)
}

internal class ProfileBlobStorage(private val cipher: ProfileBlobCipher = KeystoreProfileBlobCipher) {
    fun seal(bytes: ByteArray): ByteArray = MAGIC + cipher.encrypt(byteArrayOf(1) + bytes)

    fun isSealed(bytes: ByteArray): Boolean = bytes.size >= MAGIC.size &&
        bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)

    fun open(bytes: ByteArray): ByteArray = if (isSealed(bytes)) {
        val plaintext = cipher.decrypt(bytes.copyOfRange(MAGIC.size, bytes.size))
        require(plaintext.isNotEmpty() && plaintext[0] == 1.toByte()) { "Invalid protected profile" }
        plaintext.copyOfRange(1, plaintext.size)
    } else {
        bytes // Records written before at-rest protection.
    }

    private companion object {
        val MAGIC = byteArrayOf(0, 79, 90, 69, 82, 79, 45, 83, 66, 49, 0)
    }
}

private class ProtectedProfileCodec(cipher: ProfileBlobCipher) {
    val blobs = ProfileBlobStorage(cipher)
    fun seal(profile: ProxyProfile) = profile.copy(beanBlob = blobs.seal(profile.beanBlob))
    fun open(profile: ProxyProfile) = profile.copy(beanBlob = blobs.open(profile.beanBlob))
    fun open(profiles: List<ProxyProfile>) = profiles.map(::open)
}

/** Keeps the Room interface and its transaction boundaries while encrypting every profile write. */
internal class ProtectedProxyProfileDao(
    private val raw: ProxyProfileDao,
    cipher: ProfileBlobCipher = KeystoreProfileBlobCipher,
) : ProxyProfileDao by raw {
    private val codec = ProtectedProfileCodec(cipher)

    override suspend fun insert(profile: ProxyProfile): Long = raw.insert(codec.seal(profile))
    override suspend fun insertAll(profiles: List<ProxyProfile>) = raw.insertAll(profiles.map(codec::seal))
    override suspend fun insertAllIgnoringConflicts(profiles: List<ProxyProfile>): List<Long> =
        raw.insertAllIgnoringConflicts(profiles.map(codec::seal))
    override suspend fun update(profile: ProxyProfile) = raw.update(codec.seal(profile))
    override suspend fun replaceForGroup(groupId: Long, profiles: List<ProxyProfile>) =
        raw.replaceForGroup(groupId, profiles.map(codec::seal))
    override suspend fun replaceForGroupAndReturnRemovedIds(groupId: Long, profiles: List<ProxyProfile>): Set<Long> =
        raw.replaceForGroupAndReturnRemovedIds(groupId, profiles.map(codec::seal))

    override suspend fun getById(id: Long): ProxyProfile? = raw.getById(id)?.let(codec::open)
    override suspend fun getChainMembersForRefresh(groupId: Long): List<ProxyProfile> =
        codec.open(raw.getChainMembersForRefresh(groupId))
    override fun getByIdFlow(id: Long): Flow<ProxyProfile?> = raw.getByIdFlow(id).map { it?.let(codec::open) }
    override fun getAllFlow(): Flow<List<ProxyProfile>> = raw.getAllFlow().map(codec::open)
    override fun getAllLimitedFlow(limit: Int): Flow<List<ProxyProfile>> =
        raw.getAllLimitedFlow(limit).map(codec::open)
    override fun getAutoCandidatesFlow(limit: Int): Flow<List<ProxyProfile>> =
        raw.getAutoCandidatesFlow(limit).map(codec::open)
    override fun getByGroupIdFlow(groupId: Long): Flow<List<ProxyProfile>> =
        raw.getByGroupIdFlow(groupId).map(codec::open)
    override fun getByGroupIdLimitedFlow(groupId: Long, limit: Int): Flow<List<ProxyProfile>> =
        raw.getByGroupIdLimitedFlow(groupId, limit).map(codec::open)
    override suspend fun getByGroupId(groupId: Long): List<ProxyProfile> = codec.open(raw.getByGroupId(groupId))
    override suspend fun getByGroupIdLimited(groupId: Long, limit: Int): List<ProxyProfile> =
        codec.open(raw.getByGroupIdLimited(groupId, limit))
    override suspend fun getAutoCandidatesByGroupId(groupId: Long, limit: Int): List<ProxyProfile> =
        codec.open(raw.getAutoCandidatesByGroupId(groupId, limit))

    override suspend fun updateProbeResultIfCurrent(
        id: Long, protocolType: Int, beanBlob: ByteArray, latency: Int, probeError: String?, lastProbeAt: Long,
    ): Int {
        val current = raw.getById(id) ?: return 0
        if (current.protocolType != protocolType ||
            !codec.blobs.open(current.beanBlob).contentEquals(beanBlob)
        ) {
            return 0
        }
        // The raw blob remains the compare-and-swap token, including when ciphertext changes concurrently.
        return raw.updateProbeResultIfCurrent(id, protocolType, current.beanBlob, latency, probeError, lastProbeAt)
    }
}

/** Wraps DataStore at its transaction boundary, including the restore journal copies. */
internal class ProtectedSingboxPreferences(
    private val raw: DataStore<Preferences>,
    cipher: ProfileBlobCipher = KeystoreProfileBlobCipher,
) : DataStore<Preferences> {
    private val codec = SingboxPreferencesCodec(cipher)
    override val data: Flow<Preferences> = raw.data.map(codec::open)

    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
        codec.open(raw.updateData { stored -> codec.seal(transform(codec.open(stored)), stored) })
}

/** DataStore migrations run below the wrapper, so recovery must protect its own write. */
internal class ProtectedSingboxRestoreMigration(
    private val delegate: DataMigration<Preferences>,
    cipher: ProfileBlobCipher = KeystoreProfileBlobCipher,
) : DataMigration<Preferences> {
    private val codec = SingboxPreferencesCodec(cipher)
    override suspend fun shouldMigrate(currentData: Preferences): Boolean = delegate.shouldMigrate(currentData)
    override suspend fun migrate(currentData: Preferences): Preferences =
        codec.seal(delegate.migrate(codec.open(currentData)), currentData)
    override suspend fun cleanUp() = delegate.cleanUp()
}

internal class ProtectedSingboxLegacyMigration(
    cipher: ProfileBlobCipher = KeystoreProfileBlobCipher,
) : DataMigration<Preferences> {
    private val codec = SingboxPreferencesCodec(cipher)
    override suspend fun shouldMigrate(currentData: Preferences): Boolean = codec.hasLegacy(currentData)
    override suspend fun migrate(currentData: Preferences): Preferences =
        codec.seal(codec.open(currentData), currentData)
    override suspend fun cleanUp() = Unit
}

private class SingboxPreferencesCodec(cipher: ProfileBlobCipher) {
    private val blobs = ProfileBlobStorage(cipher)

    fun open(value: Preferences): Preferences = value.toMutablePreferences().apply {
        BLOB_KEYS.forEach { key -> this[key]?.let { this[key] = blobs.open(it) } }
    }

    fun hasLegacy(value: Preferences): Boolean = BLOB_KEYS.any { key ->
        value[key]?.let { !blobs.isSealed(it) } == true
    }

    fun seal(value: Preferences, previous: Preferences): Preferences = value.toMutablePreferences().apply {
        // Reuse ciphertext for equal values, including journal entries and unchanged writes.
        val encrypted = mutableListOf<Pair<ByteArray, ByteArray>>()
        BLOB_KEYS.forEach { key ->
            previous[key]?.takeIf(blobs::isSealed)?.let { stored ->
                encrypted.add(blobs.open(stored) to stored)
            }
        }
        BLOB_KEYS.forEach { key ->
            this[key]?.let { bytes ->
                val original = previous[key]?.takeIf(blobs::isSealed)
                val result = original?.takeIf { blobs.open(it).contentEquals(bytes) }
                    ?: encrypted.firstOrNull { it.first.contentEquals(bytes) }?.second
                    ?: blobs.seal(bytes).also { encrypted.add(bytes to it) }
                this[key] = result
            }
        }
    }

    private companion object {
        val BLOB_KEYS = listOf(
            byteArrayPreferencesKey("singbox_vless_bean"),
            byteArrayPreferencesKey("restore.pending.old.bean"),
            byteArrayPreferencesKey("restore.pending.new.bean"),
        )
    }
}

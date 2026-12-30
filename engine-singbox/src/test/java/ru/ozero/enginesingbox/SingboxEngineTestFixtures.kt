package ru.ozero.enginesingbox

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyChainStep
import ru.ozero.singboxroom.entity.ProxyProfile
import java.net.ServerSocket

internal fun openLocalSocksListener(): ServerSocket {
    val server = ServerSocket(0)
    Thread {
        while (!server.isClosed) {
            runCatching {
                server.accept().use { socket ->
                    val input = socket.getInputStream()
                    val output = socket.getOutputStream()
                    val version = input.read()
                    val methodsCount = input.read()
                    repeat(methodsCount.coerceAtLeast(0)) { input.read() }
                    if (version == 0x05) {
                        output.write(byteArrayOf(0x05, 0x00))
                        output.flush()
                    }
                }
            }
        }
    }.apply { isDaemon = true }.start()
    return server
}

internal fun openInvalidLocalListener(): ServerSocket {
    val server = ServerSocket(0)
    Thread {
        while (!server.isClosed) {
            runCatching {
                server.accept().use { socket ->
                    socket.getOutputStream().write(byteArrayOf(0x04, 0xff.toByte()))
                }
            }
        }
    }.apply { isDaemon = true }.start()
    return server
}

internal fun buildEngine(chainProfileIds: List<Long> = emptyList()): SingboxEngine =
    SingboxEngine(
        context = unboundContext(),
        dataStore = fakeDataStore(),
        profileDao = fakeProfileDao(),
        proxyChainDao = fakeProxyChainDao(chainProfileIds),
    )

internal fun unboundContext(): Context =
    object : ContextWrapper(
        mockk<Context>(relaxed = true) {
            every { packageName } returns "ru.ozero.app"
        },
    ) {
        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean = false
        override fun unbindService(conn: ServiceConnection) = Unit
    }

internal fun makeVlessBlob(host: String = "proxy.example.com"): ByteArray =
    KryoSerializer.serialize(
        VLESSBean().apply {
            uuid = "12345678-1234-1234-1234-123456789abc"
            serverAddress = host
            serverPort = 443
            type = "tcp"
            security = "none"
        },
    )

internal fun fakeDataStore(): DataStore<Preferences> {
    val flow = MutableStateFlow<Preferences>(mutablePreferencesOf())
    return object : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val updated = transform(flow.value)
            flow.value = updated
            return updated
        }
    }
}

internal fun fakeProfileDao(): ProxyProfileDao =
    object : ProxyProfileDao {
        override fun getAllFlow(): Flow<List<ProxyProfile>> = MutableStateFlow(emptyList())
        override fun getAllLimitedFlow(limit: Int): Flow<List<ProxyProfile>> = MutableStateFlow(emptyList())
        override fun getAutoCandidatesFlow(limit: Int): Flow<List<ProxyProfile>> = MutableStateFlow(emptyList())
        override fun getByGroupIdFlow(groupId: Long): Flow<List<ProxyProfile>> = MutableStateFlow(emptyList())
        override fun getByGroupIdLimitedFlow(groupId: Long, limit: Int): Flow<List<ProxyProfile>> =
            MutableStateFlow(emptyList())
        override suspend fun getByGroupId(groupId: Long): List<ProxyProfile> = emptyList()
        override suspend fun getByGroupIdLimited(groupId: Long, limit: Int): List<ProxyProfile> = emptyList()
        override suspend fun getAutoCandidatesByGroupId(groupId: Long, limit: Int): List<ProxyProfile> =
            emptyList()
        override suspend fun getChainMembersForRefresh(groupId: Long) = emptyList<ProxyProfile>()
        override suspend fun getById(id: Long): ProxyProfile? = null
        override fun getByIdFlow(id: Long): Flow<ProxyProfile?> = MutableStateFlow(null)
        override suspend fun insert(profile: ProxyProfile): Long = profile.id
        override suspend fun insertAll(profiles: List<ProxyProfile>) = Unit
        override suspend fun insertAllIgnoringConflicts(profiles: List<ProxyProfile>): List<Long> =
            profiles.map { it.id.takeIf { id -> id != 0L } ?: 1L }
        override suspend fun deleteByGroupId(groupId: Long) = Unit
        override suspend fun getIdsByGroupId(groupId: Long): List<Long> = emptyList()
        override suspend fun deleteByIds(ids: List<Long>) = Unit
        override suspend fun replaceForGroup(groupId: Long, profiles: List<ProxyProfile>) = Unit
        override suspend fun updateProbeResult(
            id: Long,
            latency: Int,
            probeError: String?,
            lastProbeAt: Long,
        ) = Unit
        override suspend fun updateProbeResultIfCurrent(
            id: Long,
            protocolType: Int,
            beanBlob: ByteArray,
            latency: Int,
            probeError: String?,
            lastProbeAt: Long,
        ): Int = 0
        override suspend fun countByGroupId(groupId: Long): Int = 0
        override suspend fun update(profile: ProxyProfile) = Unit
        override suspend fun delete(profile: ProxyProfile) = Unit
    }

internal fun fakeProxyChainDao(profileIds: List<Long> = emptyList()): ProxyChainDao =
    object : ProxyChainDao {
        private val steps = profileIds.mapIndexed { index, profileId ->
            ProxyChainStep(profileId = profileId, userOrder = index)
        }
        override fun getAllFlow(): Flow<List<ProxyChainStep>> = MutableStateFlow(steps)
        override suspend fun getAll(): List<ProxyChainStep> = steps
        override fun getEditorStepsFlow(): Nothing = error("No editor")
        override suspend fun deleteUnusedReferences() = Unit
        override suspend fun deleteSteps() = Unit
        override suspend fun deleteStepsByProfileIds(profileIds: Set<Long>) = Unit
        override suspend fun insertAll(steps: List<ProxyChainStep>) = Unit
        override suspend fun replace(profileIds: List<Long>) = Unit
    }

internal fun SingboxEngine.setPrivateField(name: String, value: Any) {
    val state = runtimeStateForTest()
    val field = state.javaClass.getDeclaredField(name)
    field.isAccessible = true
    field.set(state, value)
}

internal fun SingboxEngine.privateIntField(name: String): Int {
    val state = runtimeStateForTest()
    val field = state.javaClass.getDeclaredField(name)
    field.isAccessible = true
    return field.getInt(state)
}

internal fun SingboxEngine.privateBooleanField(name: String): Boolean {
    val state = runtimeStateForTest()
    val field = state.javaClass.getDeclaredField(name)
    field.isAccessible = true
    return field.getBoolean(state)
}

internal fun SingboxEngine.privateField(name: String): Any? {
    val state = runtimeStateForTest()
    val field = state.javaClass.getDeclaredField(name)
    field.isAccessible = true
    return field.get(state)
}

internal fun SingboxEngine.runtimeStateForTest(): Any =
    javaClass.getDeclaredField("state").apply { isAccessible = true }.get(this)

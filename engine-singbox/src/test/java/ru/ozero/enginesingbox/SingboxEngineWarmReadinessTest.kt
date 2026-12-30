package ru.ozero.enginesingbox

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyChainStep
import ru.ozero.singboxroom.entity.ProxyProfile
import java.net.ServerSocket
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SingboxEngineWarmReadinessTest {

    @Test
    fun `awaitReady fast fails warm auto select without clearing active port`() = runTest {
        val engine = buildEngine()
        engine.routedProbe = SingboxRoutedProbe { SingboxHttp204RoutedProbe.LATENCY_FAILED }
        val process = mockk<ISingboxEngineProcess>()
        every { process.runtimeRunning() } returnsMany listOf(false, true)
        engine.setPrivateField("proxy", process)
        engine.setPrivateField("activeSocksPort", 49408)
        engine.setPrivateField("activeAutoSelect", true)

        val result = engine.awaitReady()

        val failure = assertIs<EnginePlugin.ReadyResult.Timeout>(result)
        assertTrue(failure.reason.contains("not running"))
        assertEquals(49408, engine.privateIntField("activeSocksPort"))
        assertEquals(true, engine.privateBooleanField("activeAutoSelect"))
    }

    @Test
    fun `proxy mode auto select readiness uses local SOCKS when runtime is available`() = runTest {
        val engine = buildEngine()
        var routedProbeCalls = 0
        engine.routedProbe = SingboxRoutedProbe {
            routedProbeCalls++
            42L
        }
        val process = mockk<ISingboxEngineProcess>()
        every { process.startProxyMode(any(), any(), any()) } returns Unit
        every { process.runtimeRunning() } returns true
        engine.setPrivateField("proxy", process)

        assertIs<StartResult.Success>(
            engine.start(
                EngineConfig.Singbox(
                    beanBlob = ByteArray(0),
                    protocolType = SingboxEngine.PROTOCOL_AUTO_SELECT,
                    autoSelectBeanBlobs = listOf(
                        makeVlessBlob("one.example.com"),
                        makeVlessBlob("two.example.com"),
                    ),
                    proxyMode = true,
                ),
                Upstream.None,
            ),
        )
        openLocalSocksListener().use { listener ->
            engine.setPrivateField("activeSocksPort", listener.localPort)

            val ready = engine.awaitReady()

            assertIs<EnginePlugin.ReadyResult.Ready>(ready)
            assertEquals(0, routedProbeCalls)
            assertEquals(listener.localPort, engine.privateIntField("activeSocksPort"))
            assertEquals(true, engine.privateBooleanField("activeAutoSelect"))
        }
        verify(exactly = 0) { process.stopAndWait(any(), any()) }
    }

    @Test
    fun `a live libbox and SOCKS listener cannot make a failed manual route ready`() = runTest {
        val engine = buildEngine()
        val process = mockk<ISingboxEngineProcess>()
        every { process.startProxyMode(any(), any(), any()) } returns Unit
        every { process.runtimeRunning() } returns true
        every { process.stopAndWait(any(), any()) } returns true
        engine.setPrivateField("proxy", process)
        val session = mockk<ManualProfileSession>()
        coEvery { session.start(any()) } returns "{}"
        every { session.isReady() } returns true
        coEvery { session.stop() } returns Unit
        engine.manualSessionFactory = { _, _ -> session }
        val config = EngineConfig.Singbox(
            KryoSerializer.serialize(testEnterpriseBean()), PersistedProtocol.ENTERPRISE_VPN.id,
            profileId = 12L, proxyMode = true,
        )
        assertIs<StartResult.Success>(engine.start(config, Upstream.None))
        openLocalSocksListener().use { listener ->
            engine.setPrivateField("activeSocksPort", listener.localPort)
            coEvery { session.probe(listener.localPort, any()) } returns
                RoutedProbeResult.Failure(RoutedProbeResult.Reason.CONNECT)
            assertIs<EnginePlugin.ReadyResult.Timeout>(engine.awaitReady())
            coVerify(exactly = 1) { session.probe(listener.localPort, any()) }
        }
        engine.stop()
        coVerify(exactly = 1) { session.stop() }
    }

    @Test
    fun `successful manual probe confirms only its original session and listener`() = runTest {
        val engine = buildEngine()
        val process = mockk<ISingboxEngineProcess>()
        every { process.runtimeRunning() } returns true
        engine.setPrivateField("proxy", process)
        val session = mockk<ManualProfileSession>()
        engine.setPrivateField("manualSession", session)
        openLocalSocksListener().use { listener ->
            val port = listener.localPort
            engine.setPrivateField("activeSocksPort", port)
            coEvery { session.probe(port, any()) } returns RoutedProbeResult.Success(0L)
            assertIs<EnginePlugin.ReadyResult.Ready>(engine.awaitReady())
            coEvery { session.probe(port, any()) } coAnswers {
                engine.setPrivateField("activeSocksPort", 0)
                RoutedProbeResult.Success(1L)
            }
            val replacedPort = assertIs<EnginePlugin.ReadyResult.Timeout>(engine.awaitReady())
            assertEquals("stale sing-box readiness", replacedPort.reason)
            engine.setPrivateField("activeSocksPort", port)
            coEvery { session.probe(port, any()) } coAnswers {
                engine.setPrivateField("manualSession", mockk<ManualProfileSession>())
                RoutedProbeResult.Success(1L)
            }
            val replacedSession = assertIs<EnginePlugin.ReadyResult.Timeout>(engine.awaitReady())
            assertEquals("stale sing-box readiness", replacedSession.reason)
            coVerify(exactly = 3) { session.probe(port, any()) }
        }
    }

    @Test
    fun `manual route exception is reported as an IO failure without dropping the runtime`() = runTest {
        val engine = buildEngine()
        val process = mockk<ISingboxEngineProcess>()
        every { process.runtimeRunning() } returns true
        val session = mockk<ManualProfileSession>()
        coEvery { session.probe(any(), any()) } throws IllegalStateException("endpoint failed")
        engine.setPrivateField("proxy", process)
        engine.setPrivateField("manualSession", session)
        openLocalSocksListener().use { listener ->
            engine.setPrivateField("activeSocksPort", listener.localPort)

            val failure = assertIs<ProbeResult.Failure>(engine.probe())

            assertEquals(ProbeResult.Failure.Code.ROUTED_PROBE_FAILED, failure.code)
            assertEquals("sing-box outbound I/O failed", failure.reason)
            assertEquals(listener.localPort, engine.privateIntField("activeSocksPort"))
        }
    }

    @Test
    fun `manual route cancellation propagates without dropping the runtime`() = runTest {
        val engine = buildEngine()
        val process = mockk<ISingboxEngineProcess>()
        every { process.runtimeRunning() } returns true
        val session = mockk<ManualProfileSession>()
        coEvery { session.probe(any(), any()) } throws CancellationException("cancelled")
        engine.setPrivateField("proxy", process)
        engine.setPrivateField("manualSession", session)
        openLocalSocksListener().use { listener ->
            engine.setPrivateField("activeSocksPort", listener.localPort)

            assertFailsWith<CancellationException> { engine.probe() }
            assertEquals(listener.localPort, engine.privateIntField("activeSocksPort"))
        }
    }

    @Test
    fun `cancellation during AIDL startup stops both the bridge and manual process`() = runTest {
        val engine = buildEngine()
        val owner = Job()
        val process = mockk<ISingboxEngineProcess>()
        every { process.startProxyMode(any(), any(), any()) } answers { owner.cancel() }
        every { process.runtimeRunning() } returns true
        every { process.stopAndWait(any(), any()) } returns true
        engine.setPrivateField("proxy", process)
        val session = mockk<ManualProfileSession>()
        coEvery { session.start(any()) } returns "{}"
        every { session.isReady() } returns true
        coEvery { session.stop() } returns Unit
        engine.manualSessionFactory = { _, _ -> session }
        val config = EngineConfig.Singbox(
            KryoSerializer.serialize(testEnterpriseBean()), PersistedProtocol.ENTERPRISE_VPN.id,
            profileId = 12L, proxyMode = true,
        )
        val attempt = launch(owner) { engine.start(config, Upstream.None) }
        attempt.join()
        assertTrue(attempt.isCancelled)
        verify(exactly = 1) { process.stopAndWait(any(), any()) }
        coVerify(exactly = 1) { session.stop() }
        assertEquals(0, engine.privateIntField("activeSocksPort"))
    }

    private fun openLocalSocksListener(): ServerSocket {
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

    private fun buildEngine(): SingboxEngine =
        SingboxEngine(
            context = unboundContext(),
            dataStore = fakeDataStore(),
            profileDao = fakeProfileDao(),
            proxyChainDao = fakeProxyChainDao(),
        )

    private fun unboundContext(): Context =
        object : ContextWrapper(
            mockk<Context>(relaxed = true) {
                every { packageName } returns "ru.ozero.app"
            },
        ) {
            override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean = false
            override fun unbindService(conn: ServiceConnection) = Unit
        }

    private fun makeVlessBlob(host: String): ByteArray =
        KryoSerializer.serialize(
            VLESSBean().apply {
                uuid = "12345678-1234-1234-1234-123456789abc"
                serverAddress = host
                serverPort = 443
                type = "tcp"
                security = "none"
            },
        )

    private fun fakeDataStore(): DataStore<Preferences> {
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

    private fun fakeProfileDao(): ProxyProfileDao =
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

    private fun fakeProxyChainDao(): ProxyChainDao =
        object : ProxyChainDao {
            override fun getAllFlow(): Flow<List<ProxyChainStep>> = MutableStateFlow(emptyList())
            override suspend fun getAll(): List<ProxyChainStep> = emptyList()
            override fun getEditorStepsFlow(): Nothing = error("No editor")
            override suspend fun deleteUnusedReferences() = Unit
            override suspend fun deleteSteps() = Unit
            override suspend fun deleteStepsByProfileIds(profileIds: Set<Long>) = Unit
            override suspend fun insertAll(steps: List<ProxyChainStep>) = Unit
            override suspend fun replace(profileIds: List<Long>) = Unit
        }

    private fun SingboxEngine.setPrivateField(name: String, value: Any) {
        val state = runtimeStateForTest()
        val field = state.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.set(state, value)
    }

    private fun SingboxEngine.privateIntField(name: String): Int {
        val state = runtimeStateForTest()
        val field = state.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.getInt(state)
    }

    private fun SingboxEngine.privateBooleanField(name: String): Boolean {
        val state = runtimeStateForTest()
        val field = state.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.getBoolean(state)
    }
}

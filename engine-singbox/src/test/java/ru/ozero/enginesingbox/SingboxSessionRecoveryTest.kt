package ru.ozero.enginesingbox

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.PersistentLogger
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.VpnSocketProtector
import ru.ozero.enginescore.VpnSocketProtectorHolder
import ru.ozero.enginescore.WireGuardOutboundConfig
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.ShadowsocksBean
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxfmt.VMessBean
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyChainStep
import ru.ozero.singboxroom.entity.ProxyProfile
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SingboxSessionRecoveryTest {
    private val context = mockk<Context>(relaxed = true)
    private val store = mockk<DataStore<Preferences>>()
    private val profiles = mockk<ProxyProfileDao>()
    private val chain = mockk<ProxyChainDao>()
    private val process = mockk<ISingboxEngineProcess>(relaxed = true)
    private val binder = mockk<IBinder>(relaxed = true)
    private val component = mockk<ComponentName>()
    private val connections = mutableListOf<ServiceConnection>()
    private val deaths = mutableListOf<IBinder.DeathRecipient>()
    private val engine = SingboxEngine(context, store, profiles, chain)
    private val selected = longPreferencesKey("singbox_selected_profile_id")

    init {
        every { binder.queryLocalInterface(any()) } returns process
        every { binder.linkToDeath(capture(deaths), 0) } returns Unit
        every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } answers {
            val connection = secondArg<ServiceConnection>()
            connections += connection
            connection.onServiceConnected(component, binder)
            true
        }
        every { process.runtimeRunning() } returns true
        every { process.stopAndWait(any(), any()) } returns true
    }

    @Test
    fun `a replacement service delivered during proxy readiness never receives rollback for the old owner`() = runTest {
        val replacement = replaceProcessDuringReadiness()
        val owners = mutableListOf<Long>()
        every { process.startProxyMode(capture(owners), any(), any()) } returns Unit
        val proxy = config(proxy = true)
        assertEquals(StartResult.Failure("stale sing-box proxy start"), engine.start(proxy, Upstream.None))
        verify(exactly = 1) { process.stopAndWait(owners.single(), any()) }
        verify(exactly = 0) { replacement.stopAndWait(any(), any()) }
        assertIs<ExitNodeStrategy.Unavailable>(engine.exitNodeStrategy(0))

        assertIs<StartResult.Success>(engine.start(proxy, Upstream.None))
        verify(exactly = 1) { replacement.startProxyMode(any(), any(), any()) }
        engine.stop()
        verify(exactly = 1) { replacement.stopAndWait(any(), any()) }
        assertEquals(1, connections.size)
    }

    @Test
    fun `TUN service replacement during readiness leaves the original descriptor with the caller`() = runTest {
        val replacement = replaceProcessDuringReadiness()
        val descriptor = mockk<ParcelFileDescriptor>(relaxUnitFun = true)
        val owners = mutableListOf<Long>()
        every { process.startWithConfig(capture(owners), descriptor, any(), any()) } returns Unit
        mockkStatic(ParcelFileDescriptor::class) {
            every { ParcelFileDescriptor.fromFd(61) } returns descriptor
            assertIs<StartResult.Success>(engine.start(config(), Upstream.None))
            assertEquals(TunAttachResult.Failure("stale sing-box attach"), engine.attachTun(61))
            assertEquals(TunAttachResult.Failure("attachTun called before start()"), engine.attachTun(61))
            verify(exactly = 1) { descriptor.close() }
            verify(exactly = 0) { ParcelFileDescriptor.adoptFd(61) }
            verify(exactly = 1) { process.stopAndWait(owners.single(), any()) }
            verify(exactly = 0) { replacement.stopAndWait(any(), any()) }
            assertIs<ExitNodeStrategy.Unavailable>(engine.exitNodeStrategy(0))
        }
        assertIs<StartResult.Success>(engine.start(config(proxy = true), Upstream.None))
        engine.stop()
        verify(exactly = 1) { replacement.stopAndWait(any(), any()) }
    }

    private fun replaceProcessDuringReadiness(): ISingboxEngineProcess {
        val replacement = mockk<ISingboxEngineProcess>(relaxed = true)
        val updatedBinder = mockk<IBinder>(relaxed = true)
        every { updatedBinder.queryLocalInterface(any()) } returns replacement
        every { replacement.runtimeRunning() } returns true
        every { replacement.stopAndWait(any(), any()) } returns true
        every { process.runtimeRunning() } answers {
            connections.single().onServiceConnected(component, updatedBinder)
            true
        }
        return replacement
    }

    @Test
    fun `diagnostic failure before descriptor transfer releases the duplicate without stopping an unstarted owner`() =
        runTest {
            val logger = mockk<PersistentLogger>(relaxed = true)
            val previous = PersistentLoggers.instance
            val descriptor = mockk<ParcelFileDescriptor>(relaxUnitFun = true)
            every { logger.debug(any(), match { it.startsWith("attachTun start generation=") }) } throws
                IllegalArgumentException("diagnostic unavailable")
            assertIs<StartResult.Success>(engine.start(config(), Upstream.None))
            try {
                PersistentLoggers.instance = logger
                mockkStatic(ParcelFileDescriptor::class) {
                    every { ParcelFileDescriptor.fromFd(73) } returns descriptor
                    val failure = assertIs<TunAttachResult.Failure>(engine.attachTun(73))
                    assertTrue("diagnostic unavailable" in failure.reason)
                    assertEquals(TunAttachResult.Failure("attachTun called before start()"), engine.attachTun(73))
                    verify(exactly = 1) { descriptor.close() }
                    verify(exactly = 0) { ParcelFileDescriptor.adoptFd(73) }
                    verify(exactly = 0) { process.startWithConfig(any(), any(), any(), any()) }
                    verify(exactly = 0) { process.stopAndWait(any(), any()) }
                }
            } finally {
                PersistentLoggers.instance = previous
                engine.stop()
            }
        }

    @Test
    fun `missing process metadata preserves selected profile identity and does not block a healthy proxy`() = runTest {
        val logger = mockk<PersistentLogger>(relaxed = true)
        val previous = PersistentLoggers.instance
        every { process.processId() } throws IllegalStateException("metadata unavailable")
        try {
            PersistentLoggers.instance = logger
            assertIs<StartResult.Success>(engine.start(config(proxy = true).copy(profileId = 37L), Upstream.None))
            verify(exactly = 1) {
                logger.warn(any(), match { "operation=processId" in it && "processId=-1 profileId=37" in it }, any())
            }
            verify(exactly = 1) { process.startProxyMode(any(), any(), any()) }
        } finally {
            PersistentLoggers.instance = previous
            engine.stop()
        }
    }

    @Test
    fun `binder loss during proxy health check cannot publish a stale port or stop a replacement`() = runTest {
        val owners = mutableListOf<Long>()
        val stops = mutableListOf<Long>()
        every { process.startProxyMode(capture(owners), any(), any()) } returns Unit
        every { process.stopAndWait(capture(stops), any()) } returns true
        every { process.runtimeRunning() } answers {
            deaths.single().binderDied()
            true
        }
        val selected = config(proxy = true)
        assertEquals(StartResult.Failure("stale sing-box proxy start"), engine.start(selected, Upstream.None))
        assertIs<ExitNodeStrategy.Unavailable>(engine.exitNodeStrategy(0))
        assertEquals(owners.single(), stops.single())

        val replacement = mockk<ISingboxEngineProcess>(relaxed = true)
        every { binder.queryLocalInterface(any()) } returns replacement
        every { replacement.startProxyMode(capture(owners), any(), any()) } returns Unit
        every { replacement.runtimeRunning() } returns true
        every { replacement.stopAndWait(capture(stops), any()) } returns true
        val retry = assertIs<StartResult.Success>(engine.start(selected, Upstream.None))
        assertTrue(retry.socksPort > 0)
        assertEquals(2, owners.distinct().size)
        deaths.first().binderDied()
        assertEquals(ExitNodeStrategy.ViaSocks("127.0.0.1", retry.socksPort), engine.exitNodeStrategy(0))
        verify(exactly = 0) { replacement.stopAndWait(any(), any()) }
        engine.stop()
        assertEquals(owners, stops)
        verify(exactly = 1) { process.stopAndWait(owners.first(), any()) }
        verify(exactly = 1) { replacement.stopAndWait(owners.last(), any()) }
    }

    @Test
    fun `proxy startup failures stop only the attempted owner before a clean retry`() = runTest {
        val owners = mutableListOf<Long>()
        val stops = mutableListOf<Long>()
        every { process.startProxyMode(capture(owners), any(), any()) } answers {
            when (owners.size) {
                1 -> throw IllegalStateException("token=hidden")
                2 -> throw CancellationException("cancelled")
                else -> Unit
            }
        }
        every { process.stopAndWait(capture(stops), 3000L) } answers {
            if (stops.size == 1) error("stop IPC failed")
            stops.size != 2
        }
        every { process.runtimeRunning() } throws IllegalStateException("gone") andThen false andThen true
        val config = config(proxy = true)

        assertEquals(StartResult.Failure("AIDL failed"), engine.start(config, Upstream.None))
        assertFailsWith<CancellationException> { engine.start(config, Upstream.None) }
        repeat(2) {
            val failure = assertIs<StartResult.Failure>(engine.start(config, Upstream.None))
            assertEquals("sing-box proxy runtime failed to start", failure.reason)
            assertIs<ExitNodeStrategy.Unavailable>(engine.exitNodeStrategy(0))
        }
        assertEquals(owners, stops)
        val active = assertIs<StartResult.Success>(engine.start(config, Upstream.None))
        assertEquals(ExitNodeStrategy.ViaSocks("127.0.0.1", active.socksPort), engine.exitNodeStrategy(0))
        assertEquals(1, connections.size)
        engine.stop()
        assertEquals(owners, stops)
        assertEquals(5, owners.size)
        assertEquals(4000L, engine.stopTimeoutMs())
    }

    @Test
    fun `attach IPC failures never consume the caller fd or publish a stale port`() = runTest {
        mockkStatic(ParcelFileDescriptor::class)
        try {
            val transport = mockk<ParcelFileDescriptor>(relaxed = true)
            every { ParcelFileDescriptor.fromFd(42) } returns transport
            val owners = mutableListOf<Long>()
            val stops = mutableListOf<Long>()
            every { process.stopAndWait(capture(stops), 3000L) } returns true
            every { process.startWithConfig(capture(owners), transport, any(), any()) } answers {
                when (owners.size) {
                    1 -> throw IllegalArgumentException("token=private-value")
                    2 -> throw IllegalStateException()
                    3 -> throw CancellationException("cancelled")
                    4 -> deaths.last().binderDied()
                    else -> Unit
                }
            }
            every { process.runtimeRunning() } returns true andThenThrows IllegalStateException("lost")
            repeat(5) { attempt ->
                assertIs<StartResult.Success>(engine.start(config(), Upstream.None))
                if (attempt == 2) {
                    assertFailsWith<CancellationException> { engine.attachTun(42) }
                } else {
                    val failure = assertIs<TunAttachResult.Failure>(engine.attachTun(42))
                    when (attempt) {
                        0 -> {
                            assertTrue("token=<redacted-token>" in failure.reason)
                            assertFalse("private-value" in failure.reason)
                        }
                        1 -> assertEquals("AIDL failed (IllegalStateException)", failure.reason)
                        3 -> assertEquals("stale sing-box attach", failure.reason)
                        4 -> assertEquals("sing-box runtime failed to start", failure.reason)
                    }
                }
                assertIs<ExitNodeStrategy.Unavailable>(engine.exitNodeStrategy(0))
                assertEquals(TunAttachResult.Failure("attachTun called before start()"), engine.attachTun(42))
            }
            assertEquals(2, connections.size)
            assertEquals(owners, stops)
            verify(exactly = 5) { transport.close() }
            verify(exactly = 0) { ParcelFileDescriptor.adoptFd(42) }
        } finally {
            unmockkStatic(ParcelFileDescriptor::class)
        }
    }

    @Test
    fun `stats skip remote errors and missing samples and teardown errors allow rebinding`() = runTest {
        val config = config(proxy = true)
        assertIs<StartResult.Success>(engine.start(config, Upstream.None))
        every { process.getStats() } throws IllegalStateException("lost") andThen SingboxStats() andThen
            SingboxStats(available = true, txTotal = 44, rxTotal = 18, activeConnections = 7)
        val stats = withTimeout(5000) { engine.stats().first() }

        assertEquals(44L, stats.bytesOut)
        assertEquals(18L, stats.bytesIn)
        assertEquals(7, stats.activeConnections)
        every { process.runtimeRunning() } throws IllegalStateException("unavailable")
        assertIs<EnginePlugin.ReadyResult.Timeout>(engine.awaitReady())
        every { binder.unlinkToDeath(any(), 0) } throws IllegalStateException("already unlinked")
        every { context.unbindService(any()) } throws IllegalArgumentException("already unbound")
        engine.stop()
        assertIs<ExitNodeStrategy.Unavailable>(engine.exitNodeStrategy(0))
        every { process.runtimeRunning() } returns true
        assertIs<StartResult.Success>(engine.start(config, Upstream.None))
        assertEquals(2, connections.size)
        engine.stop()
    }

    @Test
    fun `invalid auto and missing proxy wrappers fail without acquiring a binding`() = runTest {
        val config = config(proxy = true)
        val rejected = config.copy(autoSelectBeanBlobs = listOf(byteArrayOf(1, 2, 3)))
        assertEquals(StartResult.Failure("chain auto-select rejected"), engine.start(rejected, Upstream.None))
        val missing = config.copy(
            chainBeanBlobs = listOf(byteArrayOf()),
            chainProfileIds = listOf(17L),
            missingChainProfileIds = setOf(17L),
        )
        assertEquals(StartResult.Failure("chain wrapper rejected"), engine.start(missing, Upstream.None))
        assertTrue(connections.isEmpty())
        val valid = config.copy(chainBeanBlobs = listOf(blob("wrapper.example")), chainProfileIds = listOf(17L))
        assertIs<StartResult.Success>(engine.start(valid, Upstream.None))
        verify(exactly = 1) { process.startProxyMode(any(), match { "wrapper.example" in it }, any()) }
        engine.stop()
    }

    @Test
    fun `storage retries interrupted profile reads and preserves missing chain positions`() = runTest {
        val prefs = mutablePreferencesOf(selected to 1L, SingboxEngine.SINGBOX_DNS_SERVERS_KEY to setOf("192.0.2.53"))
        every { store.data } returns flowOf(prefs)
        val original = ProxyProfile(1, 1, "original", blob("original.example"), 0)
        val changed = original.copy(beanBlob = blob("updated.example"))
        val wrapper = original.copy(id = 3, beanBlob = blob("wrapper.example"))
        coEvery { profiles.getById(1L) } returnsMany listOf(original, changed, changed, changed)
        coEvery { profiles.getById(2L) } returns null
        coEvery { profiles.getById(3L) } returns wrapper
        coEvery { chain.getAll() } returns listOf(1L, 2L, 3L).mapIndexed { index, id ->
            ProxyChainStep(profileId = id, userOrder = index)
        }

        val config = assertIs<EngineConfig.Singbox>(engine.buildProxyConfigAwaitingStorage(null))

        assertTrue(config.proxyMode)
        assertEquals(1L, config.profileId)
        assertTrue(config.beanBlob.contentEquals(changed.beanBlob))
        assertEquals(listOf(2L, 3L), config.chainProfileIds)
        assertEquals(setOf(2L), config.missingChainProfileIds)
        assertTrue(config.chainBeanBlobs.first().isEmpty())
        assertTrue(config.chainBeanBlobs.last().contentEquals(wrapper.beanBlob))
        assertEquals(listOf("192.0.2.53"), config.dnsServers)
    }

    @Test
    fun `storage never publishes a profile when repeated reads disagree on identity format or existence`() = runTest {
        every { store.data } returns flowOf(mutablePreferencesOf(selected to 1L))
        coEvery { chain.getAll() } returns emptyList()
        val profile = ProxyProfile(1, 1, "profile", blob("node.example"), 0)
        for (replacement in listOf(profile.copy(id = 2), profile.copy(protocolType = 1), null)) {
            var calls = 0
            coEvery { profiles.getById(1L) } answers { if (++calls % 2 == 1) profile else replacement }

            assertNull(engine.buildProxyConfigAwaitingStorage(null))

            assertEquals(16, calls)
        }
    }

    @Test
    fun `saved profiles without a selection recover protocol and default DNS before proxy startup`() = runTest {
        val saved = byteArrayPreferencesKey("singbox_vless_bean")
        coEvery { chain.getAll() } returns emptyList()
        val beans = listOf(
            VMessBean().apply { uuid = "id" } to SingboxEngine.PROTOCOL_VMESS,
            TrojanBean().apply { password = "pw" } to SingboxEngine.PROTOCOL_TROJAN,
            ShadowsocksBean().apply { password = "pw" } to SingboxEngine.PROTOCOL_SHADOWSOCKS,
        )
        for ((bean, expected) in beans) {
            bean.serverAddress = "edge.example"
            val encoded = KryoSerializer.serialize(bean)
            val prefs = mutablePreferencesOf(saved to encoded, SingboxEngine.SINGBOX_DNS_SERVERS_KEY to emptySet())
            every { store.data } returns flowOf(prefs)
            val restored = assertIs<EngineConfig.Singbox>(engine.buildProxyConfigAwaitingStorage(null))
            assertNull(restored.profileId)
            assertTrue(restored.proxyMode)
            assertEquals(expected, restored.protocolType)
            assertEquals(EngineConfig.Singbox.DEFAULT_DNS_SERVERS, restored.dnsServers)
            assertIs<StartResult.Success>(engine.start(restored, Upstream.None))
            engine.stop()
        }
        every { store.data } returns flowOf(mutablePreferencesOf(saved to byteArrayOf()))
        assertNull(engine.buildProxyConfig(null))
    }

    @Test
    fun `auto selection drops rejected and oversized profiles but preserves supported endpoint order`() = runTest {
        val candidates = listOf(
            "192.0.2.1" to "aF09",
            "[2001:db8::1]" to "01",
            "host.with.four.labels" to "1",
            "1.2.3.256" to "gg",
            "1.2.3.-1" to "00".repeat(9),
            "edge.example" to "!!",
        ).mapIndexed { index, (address, shortId) ->
            KryoSerializer.serialize(
                VLESSBean().apply {
                    serverAddress = address
                    uuid = "id-$index"
                    realityShortId = shortId
                    realityPublicKey = if (index == 0) "A".repeat(43) else "!"
                    if (index == 0) {
                        host = "host.example"
                        sni = "sni.example"
                        security = "reality"
                    }
                },
            )
        }
        val invalid = listOf(
            ByteArray(65_537),
            KryoSerializer.serialize(ShadowsocksBean().apply { serverAddress = "invalid.example" }),
            KryoSerializer.serialize(
                VLESSBean().apply {
                    serverAddress = "invalid.example"
                    host = "bad.example"
                    sni = "bad.example"
                },
            ),
            KryoSerializer.serialize(VLESSBean().apply { serverAddress = "invalid.example" }),
        )
        val config = config(proxy = true).copy(
            autoSelectBeanBlobs = invalid + candidates,
            autoSelectProfileIds = listOf(10L, 11L, 12L),
        )
        val json = mutableListOf<String>()
        every { process.startProxyMode(any(), capture(json), any()) } returns Unit
        assertIs<StartResult.Success>(engine.start(config, Upstream.None))
        val outbounds = JSONObject(json.single()).getJSONArray("outbounds")
        val tags = outbounds.getJSONObject(0).getJSONArray("outbounds")
        assertEquals(candidates.size, tags.length())
        repeat(candidates.size) { i ->
            val outbound = outbounds.getJSONObject(i + 1)
            assertEquals("id-$i", outbound.getString("uuid"))
            assertEquals(tags.getString(i), outbound.getString("tag"))
        }
        assertFalse("invalid.example" in json.single())
        engine.stop()
    }

    @Test
    fun `invalid selected profile and missing tail wrapper fail before service binding`() = runTest {
        val unsupported = config(proxy = true).copy(
            beanBlob = KryoSerializer.serialize(VLESSBean().apply { serverAddress = "edge.example" }),
        )
        assertEquals(
            StartResult.Failure("chain selected profile rejected: MISSING_CREDENTIALS"),
            engine.start(unsupported, Upstream.None),
        )
        val missing = config().copy(chainProfileIds = listOf(18L), missingChainProfileIds = setOf(18L))
        assertEquals(StartResult.Failure("config failed: UNSUPPORTED_PROFILE"), engine.start(missing, Upstream.None))
        val mismatch = config().copy(protocolType = SingboxEngine.PROTOCOL_TROJAN)
        assertEquals(StartResult.Failure("config failed: PROTOCOL_MISMATCH"), engine.start(mismatch, Upstream.None))
        val malformed = VLESSBean().apply {
            serverAddress = "edge.example"
            uuid = "id"
            type = "grpc"
            grpcServiceName = "{invalid"
        }
        assertEquals(
            StartResult.Failure("config failed: CONFIG_GENERATION_FAILED"),
            engine.start(config().copy(beanBlob = KryoSerializer.serialize(malformed)), Upstream.None),
        )
        assertTrue(connections.isEmpty())
    }

    @Test
    fun `WireGuard chain routes through supplied socks and owns each protector descriptor once`() = runTest {
        val wg = WireGuardOutboundConfig("private", "public", "edge.example", 51820, listOf("192.0.2.4/32"))
        val config = config(proxy = true).copy(wireGuardConfig = wg, beanBlob = byteArrayOf())
        val json = mutableListOf<String>()
        val guards = mutableListOf<ISingboxProtector>()
        every { process.startProxyMode(any(), capture(json), capture(guards)) } returns Unit
        assertIs<StartResult.Success>(engine.start(config, Upstream.Socks5("127.0.0.1", 9999)))
        val outbounds = JSONObject(json.single()).getJSONArray("outbounds")
        val byTag = (0 until outbounds.length()).map(outbounds::getJSONObject).associateBy { it.getString("tag") }
        val outbound = byTag.values.single { it.getString("type") == "wireguard" }
        assertEquals(9999, byTag.getValue(outbound.getString("detour")).getInt("server_port"))
        val protector = VpnSocketProtector { it == 42 }
        VpnSocketProtectorHolder.bind(protector)
        try {
            for (descriptor in listOf(41, 42)) {
                val socket = mockk<ParcelFileDescriptor>(relaxed = true)
                every { socket.fd } returns descriptor
                assertEquals(descriptor == 42, guards.single().protect(socket))
                verify(exactly = 1) { socket.close() }
            }
        } finally {
            VpnSocketProtectorHolder.unbind(protector)
            engine.stop()
        }
    }

    @Test
    fun `process loss callback failures do not strand bindings or affect the next owner`() = runTest {
        var notifications = 0
        val monitored = SingboxEngine(context, store, profiles, chain) {
            notifications++
            error("observer failed")
        }
        val config = config(proxy = true)
        every { process.processId() } throws IllegalStateException("unknown process")
        repeat(3) { index ->
            assertIs<StartResult.Success>(monitored.start(config, Upstream.None))
            val current = connections.last()
            when (index) {
                0 -> current.onServiceDisconnected(component)
                1 -> current.onBindingDied(component)
                else -> deaths.last().binderDied()
            }
            assertIs<ExitNodeStrategy.Unavailable>(monitored.exitNodeStrategy(0))
            current.onServiceDisconnected(component)
            current.onBindingDied(component)
            deaths.last().binderDied()
            assertEquals(index + 1, notifications)
            verify(exactly = 1) { context.unbindService(current) }
        }
        assertIs<StartResult.Success>(monitored.start(config, Upstream.None))
        monitored.stop()
        assertEquals(4, connections.size)
        assertEquals(3, notifications)
    }

    @Test
    fun `binder dying during final health check rolls back the prepared TUN chain`() = runTest {
        val selected = config().copy(
            profileId = 51L,
            chainBeanBlobs = listOf(blob("wrapper.example")),
            chainProfileIds = listOf(52L),
        )
        val owners = mutableListOf<Long>()
        val stops = mutableListOf<Long>()
        val descriptor = mockk<ParcelFileDescriptor>(relaxUnitFun = true)
        val configs = mutableListOf<String>()
        every { process.startWithConfig(capture(owners), descriptor, capture(configs), any()) } returns Unit
        every { process.stopAndWait(capture(stops), any()) } returns true
        every { process.runtimeRunning() } answers {
            deaths.single().binderDied()
            true
        }
        mockkStatic(ParcelFileDescriptor::class) {
            every { ParcelFileDescriptor.fromFd(71) } returns descriptor
            assertIs<StartResult.Success>(engine.start(selected, Upstream.None))
            assertEquals(TunAttachResult.Failure("stale sing-box attach"), engine.attachTun(71))
            assertEquals(TunAttachResult.Failure("attachTun called before start()"), engine.attachTun(71))
            verify(exactly = 1) { descriptor.close() }
            verify(exactly = 0) { ParcelFileDescriptor.adoptFd(71) }
        }
        assertEquals(owners.single(), stops.single())
        assertTrue("wrapper.example" in configs.single())
        assertTrue("node.example" in configs.single())
        assertIs<ExitNodeStrategy.Unavailable>(engine.exitNodeStrategy(0))
        engine.stop()
        verify(exactly = 1) { context.unbindService(connections.single()) }
    }

    @Test
    fun `missing IPC connection after link failure never starts a proxy owner`() = runTest {
        every { binder.linkToDeath(any(), any()) } throws IllegalStateException("dead binder")
        val failure = assertIs<StartResult.Failure>(engine.start(config(proxy = true), Upstream.None))
        assertEquals("SingboxEngineService proxy null after bind", failure.reason)
        verify(exactly = 0) { process.startProxyMode(any(), any(), any()) }
        engine.stop()
        assertIs<ExitNodeStrategy.Unavailable>(engine.exitNodeStrategy(0))
        verify(atLeast = 1) { context.unbindService(connections.single()) }
    }

    @Test
    fun `stats subscribed before binding wait for the first available process sample`() = runTest {
        val sample = async(start = CoroutineStart.UNDISPATCHED) { engine.stats().first() }
        assertFalse(sample.isCompleted)
        verify(exactly = 0) { process.getStats() }
        every { process.getStats() } returns SingboxStats(available = true, txTotal = 37, rxTotal = 49)
        assertIs<StartResult.Success>(engine.start(config(proxy = true), Upstream.None))
        val stats = withTimeout(5_000) { sample.await() }
        assertEquals(37L, stats.bytesOut)
        assertEquals(49L, stats.bytesIn)
        engine.stop()
    }

    @Test
    fun `auto selection publishes the TUN only after attachment and closes both descriptors`() = runTest {
        val selected = config().copy(
            profileId = SingboxEngine.SELECTED_AUTO,
            autoSelectBeanBlobs = listOf(blob("one.example"), blob("two.example")),
            autoSelectProfileIds = listOf(21L, 22L),
        )
        val descriptors = List(2) { mockk<ParcelFileDescriptor>(relaxUnitFun = true) }
        val payloads = mutableListOf<String>()
        every { process.startWithConfig(any(), descriptors[0], capture(payloads), any()) } returns Unit
        mockkStatic(ParcelFileDescriptor::class) {
            every { ParcelFileDescriptor.fromFd(41) } returns descriptors[0]
            every { ParcelFileDescriptor.adoptFd(41) } returns descriptors[1]
            assertIs<StartResult.Success>(engine.start(selected, Upstream.None))
            assertIs<ExitNodeStrategy.Unavailable>(engine.exitNodeStrategy(0))
            assertEquals(TunAttachResult.Success, engine.attachTun(41))
            assertIs<ExitNodeStrategy.ViaSocks>(engine.exitNodeStrategy(0))
            descriptors.forEach { descriptor -> verify(exactly = 1) { descriptor.close() } }
        }
        val outbounds = JSONObject(payloads.single()).getJSONArray("outbounds")
        assertEquals(2, outbounds.getJSONObject(0).getJSONArray("outbounds").length())
        assertEquals("one.example", outbounds.getJSONObject(1).getString("server"))
        assertEquals("two.example", outbounds.getJSONObject(2).getString("server"))
        engine.stop()
    }

    @Test
    fun `losing the binder between the health reply and publication rolls back the remote owner`() = runTest {
        val logger = mockk<PersistentLogger>(relaxed = true)
        val previous = PersistentLoggers.instance
        val descriptor = mockk<ParcelFileDescriptor>(relaxUnitFun = true)
        val owners = mutableListOf<Long>()
        every { process.startWithConfig(capture(owners), descriptor, any(), any()) } returns Unit
        every { logger.debug(any(), match { it.startsWith("attachTun AIDL returned") }) } answers {
            deaths.single().binderDied()
        }
        try {
            PersistentLoggers.instance = logger
            mockkStatic(ParcelFileDescriptor::class) {
                every { ParcelFileDescriptor.fromFd(77) } returns descriptor
                assertIs<StartResult.Success>(engine.start(config(), Upstream.None))
                assertEquals(TunAttachResult.Failure("stale sing-box attach"), engine.attachTun(77))
                assertIs<ExitNodeStrategy.Unavailable>(engine.exitNodeStrategy(0))
                verify(exactly = 1) { process.stopAndWait(owners.single(), any()) }
                verify(exactly = 1) { descriptor.close() }
                verify(exactly = 0) { ParcelFileDescriptor.adoptFd(77) }
            }
        } finally {
            PersistentLoggers.instance = previous
            engine.stop()
        }
    }

    @Test
    fun `a failed bind cannot resurrect an abandoned connection during a retry`() = runTest {
        val abandoned = mutableListOf<ServiceConnection>()
        every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } answers {
            abandoned += secondArg<ServiceConnection>()
            throw SecurityException("service permission")
        }
        assertFailsWith<SecurityException> { engine.start(config(), Upstream.None) }
        every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } answers {
            abandoned.single().onServiceConnected(component, binder)
            secondArg<ServiceConnection>().onServiceConnected(component, binder)
            true
        }
        assertIs<StartResult.Success>(engine.start(config(), Upstream.None))
        verify(exactly = 1) { context.unbindService(abandoned.single()) }
        assertEquals(1, deaths.size)
        engine.stop()
    }

    @Test
    fun `a timed out bind ignores a late callback and accepts the next generation`() = runTest {
        every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } answers {
            connections += secondArg<ServiceConnection>()
            if (connections.size > 1) connections.last().onServiceConnected(component, binder)
            true
        }
        val failure = assertIs<StartResult.Failure>(engine.start(config(), Upstream.None))
        assertTrue(failure.reason.contains("bind timeout"))
        val expired = connections.single()
        verify(exactly = 1) { context.unbindService(expired) }
        expired.onServiceConnected(component, binder)
        assertTrue(deaths.isEmpty())
        assertIs<StartResult.Success>(engine.start(config(), Upstream.None))
        expired.onBindingDied(component)
        assertEquals(1, deaths.size)
        engine.stop()
        verify(exactly = 1) { context.unbindService(connections.last()) }
    }

    @Test
    fun `explicit SOCKS upstream replaces missing stored wrappers only for that start`() = runTest {
        val missing = config(proxy = true).copy(
            chainBeanBlobs = listOf(byteArrayOf()),
            chainProfileIds = listOf(17L),
            missingChainProfileIds = setOf(17L),
        )
        val configs = mutableListOf<String>()
        every { process.startProxyMode(any(), capture(configs), any()) } returns Unit
        try {
            val result = engine.start(missing, Upstream.Socks5("127.0.0.1", 9999))
            assertTrue(assertIs<StartResult.Success>(result).socksPort > 0)
            val outbounds = JSONObject(configs.single()).getJSONArray("outbounds")
            val byTag = (0 until outbounds.length()).map(outbounds::getJSONObject).associateBy { it.getString("tag") }
            val profile = byTag.values.single { it.getString("type") == "vless" }
            val upstream = byTag.getValue(profile.getString("detour"))
            assertEquals("socks", upstream.getString("type"))
            assertEquals(9999, upstream.getInt("server_port"))
        } finally {
            engine.stop()
        }
        assertEquals(StartResult.Failure("chain wrapper rejected"), engine.start(missing, Upstream.None))
        assertEquals(1, configs.size)
        assertIs<ExitNodeStrategy.Unavailable>(engine.exitNodeStrategy(0))
    }

    @Test
    fun `corrupt proxy selection fails recovery before IPC and valid retry binds once`() = runTest {
        val valid = config(proxy = true)
        val invalid = valid.copy(protocolType = SingboxEngine.PROTOCOL_TROJAN)
        assertEquals(
            StartResult.Failure("chain recovery failed: PROTOCOL_MISMATCH"),
            engine.start(invalid, Upstream.None),
        )
        assertTrue(connections.isEmpty())
        assertIs<StartResult.Success>(engine.start(valid, Upstream.None))
        engine.stop()
        assertEquals(1, connections.size)
    }

    private fun config(proxy: Boolean = false) =
        EngineConfig.Singbox(
            beanBlob = blob("node.example"),
            protocolType = SingboxEngine.PROTOCOL_VLESS,
            proxyMode = proxy,
        )

    private fun blob(host: String) = KryoSerializer.serialize(
        VLESSBean().apply {
            uuid = "12345678-1234-1234-1234-123456789abc"
            serverAddress = host
            serverPort = 443
            type = "tcp"
            security = "none"
        },
    )
}

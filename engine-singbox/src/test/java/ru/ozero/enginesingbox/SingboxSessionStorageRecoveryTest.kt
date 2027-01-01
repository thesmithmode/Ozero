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
import io.mockk.verify
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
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
import ru.ozero.singboxroom.entity.ProxyProfile
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SingboxSessionStorageRecoveryTest {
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
    fun `removal between snapshot reads rejects both the old row and a recoverable saved bean`() = runTest {
        val saved = byteArrayPreferencesKey("singbox_vless_bean")
        val selected = longPreferencesKey("singbox_selected_profile_id")
        val blob = KryoSerializer.serialize(
            TrojanBean().apply {
                serverAddress = "edge.example"
                password = "pw"
            },
        )
        val row = ProxyProfile(
            id = 42, groupId = 1, name = "old", beanBlob = blob, protocolType = SingboxEngine.PROTOCOL_TROJAN,
        )
        coEvery { chain.getAll() } returns emptyList()
        every { store.data } returns flowOf(mutablePreferencesOf(saved to blob))
        assertIs<EngineConfig.Singbox>(engine.buildManualConfigAwaitingStorage(null))
        every { store.data } returns flowOf(mutablePreferencesOf(saved to blob, selected to row.id))
        coEvery { profiles.getById(row.id) } returns row andThen null
        assertNull(engine.buildManualConfigAwaitingStorage(null))
        assertNull(engine.buildProxyConfigAwaitingStorage(null))
    }

    @Test
    fun `local bridge publishes the policy listener in TUN and proxy modes`() = runTest {
        for (proxy in listOf(false, true)) {
            var applied = ""
            val adapter = SingboxRoutingAdapter { raw, policy, ipv6, proxyMode ->
                assertEquals("rules", policy)
                assertEquals(proxy, proxyMode)
                assertTrue(ipv6)
                val json = JSONObject(raw)
                val upstream = json.getJSONArray("outbounds").getJSONObject(0)
                assertEquals("127.0.0.1", upstream.getString("server"))
                assertEquals(1080, upstream.getInt("server_port"))
                json.put("route", JSONObject().put("final", "proxy")).toString().also { applied = it }
            }
            val bridge = SingboxEngine(context, store, profiles, chain, routingAdapter = adapter)
            val config = config(proxy).copy(localSocksBridge = true, routingConfigJson = "rules", ipv6Enabled = true)
            val result = assertIs<StartResult.Success>(bridge.start(config, Upstream.Socks5("127.0.0.1", 1080)))
            val inbounds = JSONObject(applied).getJSONArray("inbounds")
            val listener = (0 until inbounds.length()).map(inbounds::getJSONObject).single { it.has("listen_port") }
            assertEquals("127.0.0.1", listener.getString("listen"))
            assertEquals(listener.getInt("listen_port"), result.socksPort)
            assertTrue(result.socksPort in 1..65535 && result.socksPort != 1080)
            if (proxy) {
                verify(exactly = 1) { process.startProxyMode(any(), applied, any()) }
            } else {
                verify(exactly = 0) { process.startProxyMode(any(), any(), any()) }
            }
            bridge.stop()
        }
    }

    @Test
    fun `unavailable policy and chained policy fail before acquiring the service`() = runTest {
        val routed = config().copy(routingConfigJson = "rules")
        assertEquals(StartResult.Failure("routing policy unavailable"), engine.start(routed, Upstream.None))
        assertEquals(
            StartResult.Failure("routing policy unavailable for chained upstream"),
            engine.start(routed, Upstream.Socks5("127.0.0.1", 1080)),
        )
        assertTrue(connections.isEmpty())
        assertIs<StartResult.Success>(engine.start(config(), Upstream.None))
        assertEquals(1, connections.size)
        engine.stop()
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
    fun `TUN probe listener is present for single auto and chained profiles`() {
        val selected = config()
        val scenarios = listOf(
            selected to setOf("node.example"),
            selected.copy(autoSelectBeanBlobs = listOf(blob("auto.example"))) to setOf("auto.example"),
            selected.copy(chainBeanBlobs = listOf(blob("wrapper.example"))) to
                setOf("node.example", "wrapper.example"),
        )
        for ((input, expectedServers) in scenarios) {
            val result = assertIs<BuildConfigResult.Success>(buildPendingConfig(input, 39000))
            val json = JSONObject(result.json)
            val inbounds = json.getJSONArray("inbounds")
            val socks = (0 until inbounds.length()).map(inbounds::getJSONObject)
                .single { it.optString("type") == "socks" }
            assertEquals("127.0.0.1", socks.getString("listen"))
            assertEquals(39000, socks.getInt("listen_port"))
            val outbounds = json.getJSONArray("outbounds")
            val servers = (0 until outbounds.length()).map(outbounds::getJSONObject)
                .filter { it.has("server") }.map { it.getString("server") }.toSet()
            assertTrue(servers.containsAll(expectedServers))
        }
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
    fun `explicit SOCKS upstream rejects missing stored wrappers and accepts a single profile`() = runTest {
        val missing = config(proxy = true).copy(
            chainBeanBlobs = listOf(byteArrayOf()),
            chainProfileIds = listOf(17L),
            missingChainProfileIds = setOf(17L),
        )
        val configs = mutableListOf<String>()
        every { process.startProxyMode(any(), capture(configs), any()) } returns Unit
        try {
            assertEquals(
                StartResult.Failure("chain unavailable"),
                engine.start(missing, Upstream.Socks5("127.0.0.1", 9999)),
            )
            assertTrue(connections.isEmpty())
            assertTrue(configs.isEmpty())
            val result = engine.start(config(proxy = true), Upstream.Socks5("127.0.0.1", 9999))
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

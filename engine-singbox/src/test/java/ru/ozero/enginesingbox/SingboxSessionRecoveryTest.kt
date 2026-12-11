package ru.ozero.enginesingbox

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import java.util.concurrent.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.Upstream
import ru.ozero.singboxfmt.KryoSerializer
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
    fun `stats skip remote errors and unavailable samples while teardown errors do not poison a later bind`() = runTest {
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

    private fun config(proxy: Boolean = false) =
        EngineConfig.Singbox(beanBlob = blob("node.example"), protocolType = SingboxEngine.PROTOCOL_VLESS, proxyMode = proxy)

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

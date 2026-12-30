package ru.ozero.enginesingbox

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.KryoSerializer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SingboxEngineManualLifecycleTest : SingboxEngineSelectionFixture() {
    private fun config(proxyMode: Boolean = false) = EngineConfig.Singbox(
        beanBlob = KryoSerializer.serialize(testEnterpriseBean()),
        protocolType = PersistedProtocol.ENTERPRISE_VPN.id,
        profileId = 31L,
        proxyMode = proxyMode,
    )

    @Test
    fun `cancelling manual startup stops the session before a waiting stop completes`() = runTest {
        val engine = buildEngine()
        val entered = CompletableDeferred<Unit>()
        val session = mockk<ManualProfileSession>()
        coEvery { session.start(any()) } coAnswers {
            entered.complete(Unit)
            CompletableDeferred<String>().await()
        }
        coEvery { session.stop() } returns Unit
        engine.manualSessionFactory = { _, _ -> session }

        val start = launch { engine.start(config(), Upstream.None) }
        entered.await()
        val stop = launch { engine.stop() }
        start.cancelAndJoin()
        stop.join()

        coVerify(exactly = 1) { session.stop() }
        assertNull(engine.field("manualSession"))
        assertNull(engine.field("pendingConfig"))
        assertEquals(0, engine.field("activeSocksPort"))
        assertTrue(engine.isStoppedForRetry())
    }

    @Test
    fun `failed manual stop blocks another start until a confirmed retry`() = runTest {
        val engine = buildEngine()
        val session = mockk<ManualProfileSession>()
        coEvery { session.start(any()) } throws IllegalStateException("startup failed")
        coEvery { session.stop() } throws IllegalStateException("stop failed") andThen Unit
        engine.manualSessionFactory = { _, _ -> session }

        assertEquals(StartResult.Failure("manual profile startup failed"), engine.start(config(), Upstream.None))
        assertFalse(engine.isStoppedForRetry())
        assertEquals(
            StartResult.Failure("previous sing-box runtime has not stopped"),
            engine.start(config(), Upstream.None),
        )
        coVerify(exactly = 1) { session.start(any()) }

        engine.stop()
        assertTrue(engine.isStoppedForRetry())
        assertNull(engine.field("manualSession"))
        coVerify(exactly = 2) { session.stop() }
    }

    @Test
    fun `stopping a pending manual TUN clears the pending config and stops both processes`() = runTest {
        val engine = buildEngine()
        val process = mockk<ISingboxEngineProcess>()
        every { process.stopAndWait(any(), any()) } returns true
        engine.setField("proxy", process)
        val session = mockk<ManualProfileSession>()
        coEvery { session.start(any()) } returns "{}"
        every { session.isReady() } returns true
        coEvery { session.stop() } returns Unit
        engine.manualSessionFactory = { _, _ -> session }

        assertIs<StartResult.Success>(engine.start(config(), Upstream.None))
        engine.stop()

        verify(exactly = 1) { process.stopAndWait(any(), any()) }
        coVerify(exactly = 1) { session.stop() }
        assertNull(engine.field("pendingConfig"))
        assertNull(engine.field("manualSession"))
        assertTrue(engine.isStoppedForRetry())
    }

    @Test
    fun `stale manual proxy startup stops the attempted runtime without publishing it`() = runTest {
        val engine = buildEngine()
        val process = mockk<ISingboxEngineProcess>()
        every { process.startProxyMode(any(), any(), any()) } returns Unit
        every { process.runtimeRunning() } answers {
            (engine.field("lifecycleGeneration") as AtomicLong).incrementAndGet()
            true
        }
        every { process.stopAndWait(any(), any()) } returns true
        engine.setField("proxy", process)
        val session = mockk<ManualProfileSession>()
        coEvery { session.start(any()) } returns "{}"
        every { session.isReady() } returns true
        coEvery { session.stop() } returns Unit
        engine.manualSessionFactory = { _, _ -> session }

        assertEquals(StartResult.Failure("stale sing-box proxy start"), engine.start(config(true), Upstream.None))
        verify(exactly = 1) { process.stopAndWait(any(), any()) }
        coVerify(exactly = 1) { session.stop() }
        assertEquals(0, engine.field("activeSocksPort"))
        assertNull(engine.field("manualSession"))
    }

    @Test
    fun `manual profile cannot start with a chained upstream`() = runTest {
        val engine = buildEngine()
        var factoryCalled = false
        engine.manualSessionFactory = { _, _ ->
            factoryCalled = true
            error("must not construct a session")
        }

        assertEquals(
            StartResult.Failure("invalid manual profile"),
            engine.start(config(), Upstream.Socks5("127.0.0.1", 1080)),
        )
        assertFalse(factoryCalled)
    }

    @Test
    fun `lost manual session stops the pending bridge and reports process death`() = runTest {
        val died = CountDownLatch(1)
        val engine = SingboxEngine(
            context = mockk(relaxed = true),
            dataStore = fakeDataStore(),
            profileDao = fakeProfileDao(emptyMap()),
            proxyChainDao = fakeProxyChainDao(),
            onProcessDied = { died.countDown() },
        )
        val process = mockk<ISingboxEngineProcess>()
        every { process.stopAndWait(any(), any()) } returns true
        engine.setField("proxy", process)
        val session = mockk<ManualProfileSession>()
        coEvery { session.start(any()) } returns "{}"
        every { session.isReady() } returns true
        coEvery { session.monitor(any()) } throws IllegalStateException("endpoint lost")
        coEvery { session.stop() } returns Unit
        engine.manualSessionFactory = { _, _ -> session }

        assertIs<StartResult.Success>(engine.start(config(), Upstream.None))
        assertTrue(withContext(Dispatchers.IO) { died.await(10, TimeUnit.SECONDS) })

        coVerify(exactly = 1) { session.monitor(any()) }
        coVerify(exactly = 1) { session.stop() }
        verify(exactly = 1) { process.stopAndWait(any(), any()) }
        assertNull(engine.field("pendingConfig"))
        assertNull(engine.field("manualSession"))
        assertTrue(engine.isStoppedForRetry())
    }

    @Test
    fun `healthy manual session keeps monitoring until a later failure stops it`() = runTest {
        val died = CountDownLatch(1)
        val engine = SingboxEngine(
            context = mockk(relaxed = true),
            dataStore = fakeDataStore(),
            profileDao = fakeProfileDao(emptyMap()),
            proxyChainDao = fakeProxyChainDao(),
            onProcessDied = { died.countDown() },
        )
        val process = mockk<ISingboxEngineProcess>()
        every { process.stopAndWait(any(), any()) } returns true
        engine.setField("proxy", process)
        val session = mockk<ManualProfileSession>()
        coEvery { session.start(any()) } returns "{}"
        every { session.isReady() } returns true
        coEvery { session.monitor(any()) } returns true andThen false
        coEvery { session.stop() } returns Unit
        engine.manualSessionFactory = { _, _ -> session }

        assertIs<StartResult.Success>(engine.start(config(), Upstream.None))
        assertTrue(withContext(Dispatchers.IO) { died.await(10, TimeUnit.SECONDS) })

        coVerify(exactly = 2) { session.monitor(any()) }
        coVerify(exactly = 1) { session.stop() }
        verify(exactly = 1) { process.stopAndWait(any(), any()) }
        assertNull(engine.field("manualSession"))
        assertNull(engine.field("pendingConfig"))
        assertTrue(engine.isStoppedForRetry())
    }

    private fun SingboxEngine.field(name: String): Any? =
        runtimeStateForTest().let { state ->
            state.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(state)
        }

    private fun SingboxEngine.setField(name: String, value: Any?) {
        runtimeStateForTest().let { state ->
            state.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(state, value)
        }
    }
}

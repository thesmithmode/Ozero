package ru.ozero.enginesingbox

import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.Upstream
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.KryoSerializer
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SingboxEngineManualRecoveryTest : SingboxEngineSelectionFixture() {
    private val context = mockk<Context>(relaxed = true)
    private val process = mockk<ISingboxEngineProcess>()
    private val config = EngineConfig.Singbox(
        beanBlob = KryoSerializer.serialize(testEnterpriseBean()),
        protocolType = PersistedProtocol.ENTERPRISE_VPN.id,
        profileId = 31L,
    )
    private val engine = SingboxEngine(context, fakeDataStore(), fakeProfileDao(emptyMap()), fakeProxyChainDao())

    private fun prepareSession(): ManualProfileSession {
        val session = mockk<ManualProfileSession>()
        coEvery { session.start(any()) } returns "{}"
        every { session.isReady() } returns true
        coEvery { session.monitor(any()) } returns true
        coEvery { session.stop() } returns Unit
        engine.manualSessionFactory = { _, _ -> session }
        return session
    }

    private fun bindProcess(onConnected: (ServiceConnection) -> Unit = {}) {
        val binder = mockk<IBinder>(relaxed = true)
        every { binder.queryLocalInterface(any()) } returns process
        every { process.processId() } returns 123
        every { process.stopAndWait(any(), any()) } returns true
        every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } answers {
            val connection = secondArg<ServiceConnection>()
            connection.onServiceConnected(mockk(), binder)
            onConnected(connection)
            true
        }
    }

    @Test
    fun `null binding releases the endpoint and a fresh session can start`() = runTest {
        val first = prepareSession()
        every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } answers {
            secondArg<ServiceConnection>().onNullBinding(mockk())
            true
        }

        assertIs<StartResult.Failure>(engine.start(config, Upstream.None))
        coVerify(exactly = 1) { first.stop() }
        verify(exactly = 1) { context.unbindService(any()) }
        assertIs<TunAttachResult.Failure>(engine.attachTun(42))

        bindProcess()
        val replacement = prepareSession()
        assertIs<StartResult.Success>(engine.start(config, Upstream.None))
        engine.stop()
        coVerify(exactly = 1) { replacement.stop() }
    }

    @Test
    fun `cancellation during binding discards the pending TUN before a retry`() = runTest {
        val session = prepareSession()
        val startup = launch {
            val owner = coroutineContext.job
            bindProcess { owner.cancel() }
            engine.start(config, Upstream.None)
        }
        startup.join()

        assertTrue(startup.isCancelled)
        verify(exactly = 1) { process.stopAndWait(any(), any()) }
        verify(exactly = 1) { context.unbindService(any()) }
        coVerify(exactly = 1) { session.stop() }
        assertIs<TunAttachResult.Failure>(engine.attachTun(42))
        assertTrue(engine.isStoppedForRetry())
    }

    @Test
    fun `losing the service during a retry invalidates a ready endpoint before it can rebind`() = runTest {
        lateinit var oldConnection: ServiceConnection
        bindProcess { oldConnection = it }
        val first = prepareSession()
        val proxy = config.copy(proxyMode = true)
        every { process.startProxyMode(any(), any(), any()) } returns Unit
        every { process.runtimeRunning() } returns false andThen true
        assertIs<StartResult.Failure>(engine.start(proxy, Upstream.None))
        coVerify(exactly = 1) { first.stop() }

        val interrupted = prepareSession()
        coEvery { interrupted.start(any()) } coAnswers {
            oldConnection.onServiceDisconnected(mockk())
            "{}"
        }
        assertIs<StartResult.Failure>(engine.start(proxy, Upstream.None))
        verify(exactly = 1) { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) }
        verify(exactly = 1) { process.startProxyMode(any(), any(), any()) }
        assertIs<ExitNodeStrategy.Unavailable>(engine.exitNodeStrategy(0))

        val replacement = prepareSession()
        assertIs<StartResult.Success>(engine.start(proxy, Upstream.None))
        assertIs<ExitNodeStrategy.ViaSocks>(engine.exitNodeStrategy(0))
        engine.stop()
        coVerify(exactly = 1) { interrupted.stop() }
        coVerify(exactly = 1) { replacement.stop() }
    }

    @Test
    fun `a stopped endpoint cannot make a timed out bridge safe to restart`() = runTest {
        bindProcess()
        val session = prepareSession()
        val owner = slot<Long>()
        every { process.startProxyMode(capture(owner), any(), any()) } returns Unit
        every { process.runtimeRunning() } returns true
        val proxy = config.copy(proxyMode = true)
        val started = assertIs<StartResult.Success>(engine.start(proxy, Upstream.None))
        every { process.stopAndWait(owner.captured, any()) } returns false andThen true

        assertIs<TunAttachResult.Failure>(engine.attachTun(42))
        assertEquals(ExitNodeStrategy.ViaSocks("127.0.0.1", started.socksPort), engine.exitNodeStrategy(0))
        coVerify(exactly = 0) { session.stop() }
        engine.stop()
        assertFalse(engine.isStoppedForRetry())
        assertIs<ExitNodeStrategy.Unavailable>(engine.exitNodeStrategy(0))
        assertIs<StartResult.Failure>(engine.start(proxy, Upstream.None))
        coVerify(exactly = 1) { session.start(any()) }

        engine.stop()
        verify(exactly = 2) { process.stopAndWait(owner.captured, any()) }
        coVerify(exactly = 1) { session.stop() }
        assertTrue(engine.isStoppedForRetry())
        prepareSession()
        assertIs<StartResult.Success>(engine.start(proxy, Upstream.None))
        engine.stop()
    }

    @Test
    fun `failed readiness keeps a timed out runtime from restarting until stop is confirmed`() = runTest {
        bindProcess()
        val session = prepareSession()
        val owner = slot<Long>()
        every { process.startProxyMode(capture(owner), any(), any()) } returns Unit
        every { process.runtimeRunning() } returns false
        every { process.stopAndWait(any(), any()) } returns false andThen true
        val proxy = config.copy(proxyMode = true)

        assertIs<StartResult.Failure>(engine.start(proxy, Upstream.None))
        coVerify(exactly = 1) { session.stop() }
        assertFalse(engine.isStoppedForRetry())
        assertIs<StartResult.Failure>(engine.start(proxy, Upstream.None))
        coVerify(exactly = 1) { session.start(any()) }
        verify(exactly = 1) { process.startProxyMode(any(), any(), any()) }

        engine.stop()
        verify(exactly = 2) { process.stopAndWait(owner.captured, any()) }
        assertTrue(engine.isStoppedForRetry())
        every { process.runtimeRunning() } returns true
        prepareSession()
        assertIs<StartResult.Success>(engine.start(proxy, Upstream.None))
        engine.stop()
    }

    @Test
    fun `retry after a failed TUN keeps the replacement endpoint alive until explicit stop`() = runTest {
        bindProcess()
        val first = prepareSession()
        val transport = mockk<ParcelFileDescriptor>(relaxed = true)
        val raw = mockk<ParcelFileDescriptor>(relaxed = true)
        every { process.startWithConfig(any(), transport, "{}", any()) } returns Unit
        every { process.runtimeRunning() } returns false andThen true
        mockkStatic(ParcelFileDescriptor::class)
        try {
            every { ParcelFileDescriptor.fromFd(42) } returns transport
            every { ParcelFileDescriptor.adoptFd(42) } returns raw
            assertIs<StartResult.Success>(engine.start(config, Upstream.None))
            assertIs<TunAttachResult.Failure>(engine.attachTun(42))
            coVerify(exactly = 1) { first.stop() }
            verify(exactly = 0) { ParcelFileDescriptor.adoptFd(42) }
            assertIs<ExitNodeStrategy.Unavailable>(engine.exitNodeStrategy(0))

            val replacement = prepareSession()
            assertIs<StartResult.Success>(engine.start(config, Upstream.None))
            assertEquals(TunAttachResult.Success, engine.attachTun(42))
            val route = assertIs<ExitNodeStrategy.ViaSocks>(engine.exitNodeStrategy(0))
            coVerify(exactly = 1) { replacement.start(route.port) }
            verify(exactly = 1) { raw.close() }
            assertIs<TunAttachResult.Failure>(engine.attachTun(43))
            assertEquals(route, engine.exitNodeStrategy(0))
            coVerify(exactly = 0) { replacement.stop() }
            engine.stop()
            coVerify(exactly = 1) { replacement.stop() }
        } finally {
            unmockkStatic(ParcelFileDescriptor::class)
        }
    }
}

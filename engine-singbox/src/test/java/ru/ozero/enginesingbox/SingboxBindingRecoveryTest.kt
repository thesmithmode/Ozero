package ru.ozero.enginesingbox

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SingboxBindingRecoveryTest {
    private val context = mockk<Context>(relaxed = true)
    private val service = mockk<ISingboxEngineProcess>(relaxed = true)
    private val binder = mockk<IBinder>(relaxed = true)
    private val component = mockk<ComponentName>()
    private val connections = mutableListOf<ServiceConnection>()
    private var crashes = 0
    private val engine = SingboxEngine(context, mockk(), mockk(), mockk()) { crashes++ }
    private val config = EngineConfig.Singbox(
        beanBlob = KryoSerializer.serialize(
            VLESSBean().apply {
                uuid = "12345678-1234-1234-1234-123456789abc"
                serverAddress = "node.example"
                serverPort = 443
                type = "tcp"
                security = "none"
            },
        ),
        protocolType = SingboxEngine.PROTOCOL_VLESS,
        proxyMode = true,
    )

    @Test
    fun `service disconnect releases a pending manual endpoint exactly once`() = runTest {
        val stopped = CountDownLatch(1)
        val session = mockk<ManualProfileSession>()
        coEvery { session.start(any()) } returns "{}"
        every { session.isReady() } returns true
        coEvery { session.monitor(any()) } returns true
        coEvery { session.stop() } coAnswers { stopped.countDown() }
        engine.manualSessionFactory = { _, _ -> session }
        every { binder.queryLocalInterface(any()) } returns service
        every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } answers {
            val connection = secondArg<ServiceConnection>()
            connections += connection
            connection.onServiceConnected(component, binder)
            true
        }
        val manual = EngineConfig.Singbox(
            KryoSerializer.serialize(testEnterpriseBean()), PersistedProtocol.ENTERPRISE_VPN.id, profileId = 12L,
        )
        assertIs<StartResult.Success>(engine.start(manual, Upstream.None))
        connections.single().onServiceDisconnected(component)
        connections.single().onBindingDied(component)
        assertTrue(withContext(Dispatchers.IO) { stopped.await(5, TimeUnit.SECONDS) })
        engine.stop()
        assertEquals(1, crashes)
        coVerify(exactly = 1) { session.stop() }
        verify(exactly = 1) { context.unbindService(connections.single()) }
    }

    @Test
    fun `binding lost while reading the pid cannot publish the stale service`() = recover(async = false) { connection ->
        every { service.processId() } answers {
            connection.onBindingDied(component)
            71
        } andThen 72
        connection.onServiceConnected(component, binder)
    }

    @Test
    fun `binding rejected after synchronous disconnect leaves the next generation usable`() = runTest {
        every { binder.queryLocalInterface(any()) } returns service
        every { service.runtimeRunning() } returns true
        every { service.stopAndWait(any(), any()) } returns true
        every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } answers {
            val connection = secondArg<ServiceConnection>()
            connections += connection
            if (connections.size == 1) {
                connection.onServiceDisconnected(component)
                false
            } else {
                connection.onServiceConnected(component, binder)
                true
            }
        }
        assertEquals(
            StartResult.Failure("bindService failed for SingboxEngineService — registered in manifest?"),
            engine.start(config, Upstream.None),
        )
        verify(exactly = 0) { service.startProxyMode(any(), any(), any()) }
        assertEquals(1, crashes)
        assertIs<StartResult.Success>(engine.start(config, Upstream.None))
        connections.first().onServiceConnected(component, binder)
        connections.first().onBindingDied(component)
        assertEquals(1, crashes)
        engine.stop()
        verify(exactly = 1) { service.stopAndWait(any(), any()) }
        verify(exactly = 1) { context.unbindService(connections.last()) }
    }

    @Test
    fun `async death registration failure releases once without waiting for bind timeout`() = recover {
        every { binder.linkToDeath(any(), 0) } throws IllegalStateException("binder gone")
        it.onServiceConnected(component, binder)
    }

    @Test
    fun `synchronous death registration failure does not unbind a second time`() = recover(async = false) {
        every { binder.linkToDeath(any(), 0) } throws IllegalStateException("binder gone")
        it.onServiceConnected(component, binder)
    }

    @Test
    fun `a null binding permits immediate retry without reporting a process crash`() = recover(expectedCrashes = 0) {
        it.onNullBinding(component)
    }

    @Test
    fun `system disconnect before connection releases the pending bind`() = recover {
        it.onServiceDisconnected(component)
    }

    @Test
    fun `binding death before connection releases the pending bind`() = recover {
        it.onBindingDied(component)
    }

    private fun recover(
        async: Boolean = true,
        expectedCrashes: Int = 1,
        fail: (ServiceConnection) -> Unit,
    ) = runTest {
        val callbacks = Executors.newSingleThreadExecutor()
        try {
            every { binder.queryLocalInterface(any()) } returns service
            every { service.runtimeRunning() } returns true
            every { service.stopAndWait(any(), any()) } returns true
            every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } answers {
                val connection = secondArg<ServiceConnection>()
                connections += connection
                if (connections.size == 1) {
                    if (async) callbacks.execute { fail(connection) } else fail(connection)
                } else {
                    connection.onServiceConnected(component, binder)
                }
                true
            }
            val result = engine.start(config, Upstream.None)
            callbacks.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(StartResult.Failure("SingboxEngineService proxy null after bind"), result)
            assertEquals(expectedCrashes, crashes)
            val failed = connections.single()
            verify(exactly = 1) { context.unbindService(failed) }
            verify(exactly = 0) { service.startProxyMode(any(), any(), any()) }
            every { binder.linkToDeath(any(), 0) } returns Unit
            assertIs<StartResult.Success>(engine.start(config, Upstream.None))
            failed.onServiceDisconnected(component)
            failed.onBindingDied(component)
            assertEquals(expectedCrashes, crashes)
            engine.stop()
            verify(exactly = 1) { context.unbindService(connections.last()) }
            verify(exactly = 1) { service.stopAndWait(any(), any()) }
        } finally {
            callbacks.shutdownNow()
        }
    }
}

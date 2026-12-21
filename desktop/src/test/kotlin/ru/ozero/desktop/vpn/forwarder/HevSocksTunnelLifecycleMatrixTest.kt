package ru.ozero.desktop.vpn.forwarder

import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.core.SocksCredentials

class HevSocksTunnelLifecycleMatrixTest {
    @Test
    fun `successful starts normalize loopback and set platform socket mark`() {
        val cases = listOf(
            EndpointCase("localhost", "127.0.0.1", linuxRuntime(), 438),
            EndpointCase("127.20.30.40", "127.20.30.40", linuxRuntime(), 438),
            EndpointCase("::1", "::1", windowsRuntime(), null),
            EndpointCase("0:0:0:0:0:0:0:1", "::1", windowsRuntime(), null),
        )

        cases.forEach { case ->
            val provider = RecordingProvider()
            val session = proxySession(case.inputHost)
            val tunnel = start(session, provider, case.runtime)

            assertEquals(case.expectedHost, tunnel.proxyEndpoint.host)
            assertEquals(case.socketMark, tunnel.socketMark)
            assertEquals(case.expectedHost, provider.request?.proxyEndpoint?.host)
            assertEquals(case.socketMark, provider.request?.socketMark)
            assertTrue(tunnel.isProcessAlive())
            assertTrue(tunnel.isEngineAlive())
            tunnel.close()
        }
    }

    @Test
    fun `invalid and non loopback endpoints reject before provider start and close proxy`() {
        val invalidHosts = listOf("localhost.example", "10.0.0.1", "192.0.2.1", "2001:db8::1", "::gg")

        invalidHosts.forEach { host ->
            val provider = RecordingProvider()
            val closeCalls = AtomicInteger()
            val session = ProxyEngineSession(host, 1080) { closeCalls.incrementAndGet() }

            assertThrows(IllegalArgumentException::class.java) {
                start(session, provider, linuxRuntime())
            }
            assertNull(provider.request)
            assertEquals(0, provider.startCalls.get())
            assertEquals(1, closeCalls.get())
        }
    }

    @Test
    fun `startup exit closes process and proxy and reports exit code`() {
        val process = FakeProcess(awaitExit = true, exitCode = 17)
        val provider = RecordingProvider(process)
        val closeCalls = AtomicInteger()
        val session = ProxyEngineSession("127.0.0.1", 1080) { closeCalls.incrementAndGet() }

        val failure = assertThrows(IOException::class.java) {
            start(session, provider, linuxRuntime())
        }

        assertEquals("Privileged HEV provider exited during startup with code 17", failure.message)
        assertEquals(1, process.closeCalls.get())
        assertEquals(1, closeCalls.get())
    }

    @Test
    fun `provider that is not alive after startup is rejected and all acquired resources close`() {
        val process = FakeProcess(alive = false)
        val provider = RecordingProvider(process)
        val closeCalls = AtomicInteger()
        val session = ProxyEngineSession("127.0.0.1", 1080) { closeCalls.incrementAndGet() }

        val failure = assertThrows(IOException::class.java) {
            start(session, provider, linuxRuntime())
        }

        assertEquals("Privileged HEV provider did not keep HEV running", failure.message)
        assertEquals(1, process.closeCalls.get())
        assertEquals(1, closeCalls.get())
    }

    @Test
    fun `close retries only failed process cleanup and preserves proxy release`() {
        val processFailure = IllegalStateException("stop failed once")
        val process = FakeProcess(closeFailures = mutableListOf(processFailure))
        val provider = RecordingProvider(process)
        val proxyCloseCalls = AtomicInteger()
        val session = ProxyEngineSession("127.0.0.1", 1080) { proxyCloseCalls.incrementAndGet() }
        val tunnel = start(session, provider, linuxRuntime())

        assertSame(processFailure, assertThrows(IllegalStateException::class.java) { tunnel.close() })
        assertEquals(1, process.closeCalls.get())
        assertEquals(1, proxyCloseCalls.get())
        assertTrue(tunnel.isEngineAlive())

        tunnel.close()
        tunnel.close()
        assertEquals(2, process.closeCalls.get())
        assertEquals(1, proxyCloseCalls.get())
    }

    @Test
    fun `process exit releases proxy once and later close stops process`() {
        val process = FakeProcess()
        val provider = RecordingProvider(process)
        val proxyCloseCalls = AtomicInteger()
        val proxyClosed = CountDownLatch(1)
        val session = ProxyEngineSession("127.0.0.1", 1080) {
            proxyCloseCalls.incrementAndGet()
            proxyClosed.countDown()
        }
        val tunnel = start(session, provider, linuxRuntime())

        process.exit.complete(23)
        assertTrue(proxyClosed.await(2, TimeUnit.SECONDS))
        assertEquals(1, proxyCloseCalls.get())
        assertEquals(23, tunnel.exitCodeOrNull())

        tunnel.close()
        tunnel.close()
        assertEquals(1, proxyCloseCalls.get())
        assertEquals(1, process.closeCalls.get())
    }

    @Test
    fun `process exit does not block the response reader while closing proxy`() {
        val reader = Executors.newSingleThreadExecutor()
        val process = FakeProcess()
        val proxyClosed = CountDownLatch(1)
        val session = ProxyEngineSession("127.0.0.1", 1080) {
            reader.submit {}.get(2, TimeUnit.SECONDS)
            proxyClosed.countDown()
        }
        val tunnel = start(session, RecordingProvider(process), linuxRuntime())
        try {
            reader.submit { process.exit.complete(23) }.get(2, TimeUnit.SECONDS)
            assertTrue(proxyClosed.await(2, TimeUnit.SECONDS))
            assertEquals(23, tunnel.exitCodeOrNull())
        } finally {
            tunnel.close()
            reader.shutdownNow()
        }
    }

    @Test
    fun `provider request preserves credentials and runtime properties`() {
        val credentials = SocksCredentials("edge-user", "edge-password")
        val provider = RecordingProvider()
        val session = ProxyEngineSession("localhost", 1080, socksCredentials = credentials) { }

        val tunnel = start(session, provider, linuxRuntime())

        assertEquals(credentials, provider.request?.socksCredentials)
        assertEquals(HevRuntimePlatform.LINUX_X86_64, provider.request?.runtime?.platform)
        assertEquals("2.20.0-ozero.1", provider.request?.runtime?.version)
        assertEquals(438, provider.request?.socketMark)
        assertEquals(HevSocksTunnelConfig(), provider.request?.tunnel)
        tunnel.close()
    }

    private fun start(
        session: ProxyEngineSession,
        provider: HevPrivilegedProvider,
        runtime: HevRuntimeIdentity,
    ) = HevSocksTunnel.startWithRuntime(
        session,
        provider,
        HevSocksTunnelConfig(),
        null,
    ) { runtime }

    private fun proxySession(host: String) = ProxyEngineSession(host, 1080) { }

    private fun linuxRuntime() = HevRuntimeIdentity(
        "2.20.0-ozero.1",
        HevRuntimePlatform.LINUX_X86_64,
        "a".repeat(64),
        null,
    )

    private fun windowsRuntime() = HevRuntimeIdentity(
        "2.20.0",
        HevRuntimePlatform.WINDOWS_X86_64,
        "b".repeat(64),
        "c".repeat(64),
    )

    private data class EndpointCase(
        val inputHost: String,
        val expectedHost: String,
        val runtime: HevRuntimeIdentity,
        val socketMark: Int?,
    )

    private class RecordingProvider(
        private val process: FakeProcess = FakeProcess(),
    ) : HevPrivilegedProvider {
        var request: HevPrivilegedStartRequest? = null
        val startCalls = AtomicInteger()

        override fun start(request: HevPrivilegedStartRequest): HevProcessHandle {
            this.request = request
            startCalls.incrementAndGet()
            return process
        }
    }

    private class FakeProcess(
        private val awaitExit: Boolean = false,
        private val alive: Boolean = true,
        private val exitCode: Int? = null,
        private val closeFailures: MutableList<Throwable> = mutableListOf(),
    ) : HevProcessHandle {
        val closeCalls = AtomicInteger()
        val exit = CompletableFuture<Int>()
        override val onExit = exit
        override fun isAlive(): Boolean = alive && !exit.isDone
        override fun awaitExit(timeoutMillis: Long): Boolean = awaitExit
        override fun exitCodeOrNull(): Int? = exitCode ?: exit.getNow(null)
        override fun close() {
            closeCalls.incrementAndGet()
            if (closeFailures.isNotEmpty()) throw closeFailures.removeAt(0)
        }
    }
}

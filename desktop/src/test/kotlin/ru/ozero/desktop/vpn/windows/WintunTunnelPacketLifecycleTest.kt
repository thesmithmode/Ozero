package ru.ozero.desktop.vpn.windows

import com.sun.jna.Pointer
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WintunTunnelPacketLifecycleTest {
    @Test
    fun `waiting for receive does not block sends or allow close to release an active session`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closeStarted = CountDownLatch(1)
        val api = FakeWintunApi().apply {
            awaitHook = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        val tunnel = tunnel(api)
        val executor = Executors.newFixedThreadPool(3)
        try {
            val waiting = executor.submit<Boolean> { tunnel.awaitPacket(Duration.ofSeconds(5)) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val sent = executor.submit { tunnel.writePacket(byteArrayOf(0x45)) }
            sent.get(5, TimeUnit.SECONDS)
            assertArrayEquals(byteArrayOf(0x45), api.sentPackets.single())

            val closing = executor.submit {
                closeStarted.countDown()
                tunnel.close()
            }
            assertTrue(closeStarted.await(5, TimeUnit.SECONDS))
            assertFalse(closing.isDone)
            assertTrue(api.calls.isEmpty())
            release.countDown()
            waiting.get(5, TimeUnit.SECONDS)
            closing.get(5, TimeUnit.SECONDS)
            assertEquals(listOf("end-session", "close-adapter", "close-library"), api.calls)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `read returns packets and empty receive while await converts and bounds timeout`() {
        val api = FakeWintunApi().apply {
            receivedPacket = byteArrayOf(0x45, 0, 0, 20)
            awaitResult = true
        }
        val tunnel = tunnel(api)

        assertEquals("OzeroTest", tunnel.name)
        assertEquals("OzeroTest", tunnel.config.adapterName)
        assertArrayEquals(byteArrayOf(0x45, 0, 0, 20), tunnel.readPacket())
        api.receivedPacket = null
        assertEquals(null, tunnel.readPacket())
        assertTrue(tunnel.awaitPacket(Duration.ofMillis(25)))
        api.awaitResult = false
        assertFalse(tunnel.awaitPacket(Duration.ofMillis(0x1_0000_0000L)))
        assertEquals(listOf(25, 0xFFFF_FFFF.toInt()), api.awaitTimeouts)

        assertThrows(IllegalArgumentException::class.java) {
            tunnel.awaitPacket(Duration.ofMillis(-1))
        }
        assertEquals(2, api.awaitTimeouts.size)
        tunnel.close()
    }

    @Test
    fun `write validates packet bounds and propagates native send failure`() {
        val api = FakeWintunApi()
        val tunnel = tunnel(api)

        assertThrows(IllegalArgumentException::class.java) { tunnel.writePacket(byteArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) {
            tunnel.writePacket(ByteArray(65_536))
        }
        assertTrue(api.sentPackets.isEmpty())

        val largestPacket = ByteArray(65_535)
        tunnel.writePacket(largestPacket)
        assertArrayEquals(largestPacket, api.sentPackets.single())
        api.sentPackets.clear()

        val packet = byteArrayOf(0x60, 1, 2, 3)
        tunnel.writePacket(packet)
        assertArrayEquals(packet, api.sentPackets.single())

        val sendFailure = IllegalStateException("Wintun send failed")
        api.sendFailure = sendFailure
        assertSame(
            sendFailure,
            assertThrows(IllegalStateException::class.java) {
                tunnel.writePacket(byteArrayOf(0x45))
            },
        )
        tunnel.close()
    }

    @Test
    fun `close is idempotent and attempts every cleanup stage while preserving failures`() {
        val api = FakeWintunApi()
        val tunnel = tunnel(api)

        tunnel.close()
        tunnel.close()

        assertEquals(listOf("end-session", "close-adapter", "close-library"), api.calls)
        assertThrows(IllegalStateException::class.java) { tunnel.readPacket() }

        val failingApi = FakeWintunApi().apply {
            endFailure = IllegalStateException("end session failed")
            closeAdapterFailure = IllegalArgumentException("close adapter failed")
            closeLibraryFailure = IllegalStateException("close library failed")
        }
        val failingTunnel = tunnel(failingApi)
        val failure = assertThrows(IllegalStateException::class.java) { failingTunnel.close() }

        assertSame(failingApi.endFailure, failure)
        assertEquals(
            listOf(failingApi.closeAdapterFailure, failingApi.closeLibraryFailure),
            failure.suppressed.toList(),
        )
        assertEquals(listOf("end-session", "close-adapter", "close-library"), failingApi.calls)
        failingTunnel.close()
        assertEquals(listOf("end-session", "close-adapter", "close-library"), failingApi.calls)
    }

    @Test
    fun `opening a packet session reuses or creates an adapter and transfers ownership`(@TempDir root: Path) {
        val dll = Files.createFile(root.resolve("wintun.dll"))
        for (existing in listOf(false, true)) {
            val api = FakeWintunApi().apply { existingAdapter = existing }
            WintunTunnel.open(dll, WintunConfig(), true) { path ->
                assertEquals(dll, path)
                api
            }.use { tunnel ->
                assertEquals("Ozero", tunnel.name)
                assertEquals(listOf("open", "start"), api.calls.filterNot { it == "create" })
                assertEquals(!existing, "create" in api.calls)
            }
            assertEquals(listOf("end-session", "close-adapter", "close-library"), api.calls.takeLast(3))
        }
    }

    @Test
    fun `packet startup failures clean only resources already acquired`(@TempDir root: Path) {
        val config = WintunConfig()
        assertThrows(IllegalStateException::class.java) {
            WintunTunnel.open(root, config, false) { throw AssertionError() }
        }
        assertThrows(IllegalArgumentException::class.java) {
            WintunTunnel.open(root, config, true) { throw AssertionError() }
        }
        val dll = Files.createFile(root.resolve("wintun.dll"))
        val absent = FakeWintunApi().apply { canCreate = false }
        assertThrows(WintunException::class.java) { WintunTunnel.open(dll, config, true) { absent } }
        assertEquals(listOf("open", "create", "close-library"), absent.calls)
        val failed = FakeWintunApi().apply {
            canStart = false
            closeAdapterFailure = IllegalStateException("cleanup")
        }
        val failure = assertThrows(WintunException::class.java) { WintunTunnel.open(dll, config, true) { failed } }
        assertTrue(failure.message.orEmpty().contains("packet session"))
        assertEquals(listOf("open", "create", "start", "close-adapter", "close-library"), failed.calls)
    }

    @Test
    fun `exclusive service adapter rejects existing names and lookup errors`(@TempDir root: Path) {
        val dll = Files.createFile(root.resolve("wintun.dll"))
        val config = WintunConfig()
        val existing = FakeWintunApi().apply { existingAdapter = true }
        assertThrows(WintunException::class.java) { WintunTunnel.createExclusive(dll, config, true) { existing } }
        assertEquals(listOf("open", "close-adapter", "close-library"), existing.calls)

        val denied = FakeWintunApi().apply { windowsError = 5 }
        assertThrows(WintunException::class.java) { WintunTunnel.createExclusive(dll, config, true) { denied } }
        assertEquals(listOf("open", "close-library"), denied.calls)

        val absent = FakeWintunApi().apply { windowsError = 1168 }
        WintunTunnel.createExclusive(dll, config, true) { absent }.close()
        assertEquals(listOf("open", "create", "start", "end-session", "close-adapter", "close-library"), absent.calls)
    }

    @Test
    fun `exclusive startup retains adapter if native cleanup must be retried`(@TempDir root: Path) {
        val dll = Files.createFile(root.resolve("wintun.dll"))
        val api = FakeWintunApi().apply {
            windowsError = 1168
            canStart = false
            closeAdapterFailure = IllegalStateException("busy")
        }
        val failure = assertThrows(WintunStartupCleanupException::class.java) {
            WintunTunnel.createExclusive(dll, WintunConfig(), true) { api }
        }
        assertEquals(listOf("open", "create", "start", "close-adapter"), api.calls)
        api.closeAdapterFailure = null
        failure.pendingCleanup.close()
        assertEquals(listOf("open", "create", "start", "close-adapter", "close-adapter", "close-library"), api.calls)
    }

    @Test
    fun `exclusive session retires immediately and retries cleanup in dependency order`(@TempDir root: Path) {
        val dll = Files.createFile(root.resolve("wintun.dll"))
        val api = FakeWintunApi().apply {
            windowsError = 1168
            endFailure = IllegalStateException("end")
            closeAdapterFailure = IllegalStateException("adapter")
            closeLibraryFailure = IllegalStateException("library")
        }
        val tunnel = WintunTunnel.createExclusive(dll, WintunConfig(), true) { api }
        assertThrows(IllegalStateException::class.java) { tunnel.close() }
        assertThrows(IllegalStateException::class.java) { tunnel.readPacket() }
        assertEquals(listOf("end-session"), api.calls.drop(3))

        api.endFailure = null
        assertThrows(IllegalStateException::class.java) { tunnel.close() }
        assertEquals(listOf("end-session", "end-session", "close-adapter"), api.calls.drop(3))

        api.closeAdapterFailure = null
        assertThrows(IllegalStateException::class.java) { tunnel.close() }
        api.closeLibraryFailure = null
        tunnel.close()
        tunnel.close()
        assertEquals(
            listOf("end-session", "end-session", "close-adapter", "close-adapter", "close-library", "close-library"),
            api.calls.drop(3),
        )
    }

    @Test
    fun `adapter lease retries cleanup while retaining exclusive ownership and never starts a session`() {
        for (existing in listOf(false, true)) {
            val api = FakeWintunApi().apply {
                existingAdapter = existing
                closeAdapterFailure = IllegalStateException("busy")
            }
            val lease = WintunAdapterLease.openOrCreate("Ozero", "Ozero VPN", true, {
                AutoCloseable { api.calls += "unlock" }
            }) { api }
            assertThrows(IllegalStateException::class.java) { lease.close() }
            val acquisition = if (existing) listOf("open") else listOf("open", "create")
            assertEquals(acquisition + "close-adapter", api.calls)
            api.closeAdapterFailure = null
            lease.close()
            lease.close()
            assertEquals(acquisition + listOf("close-adapter", "close-adapter", "close-library", "unlock"), api.calls)
        }
    }

    @Test
    fun `adapter rejects invalid hosts and names before locking and unlocks after native failures`() {
        val api = FakeWintunApi().apply { canCreate = false }
        val mutex = {
            api.calls += "lock"
            AutoCloseable { api.calls += "unlock" }
        }
        assertThrows(IllegalStateException::class.java) {
            WintunAdapterLease.openOrCreate("Ozero", "VPN", false, mutex) { api }
        }
        assertThrows(IllegalArgumentException::class.java) {
            WintunAdapterLease.openOrCreate("Other", "VPN", true, mutex) { api }
        }
        assertTrue(api.calls.isEmpty())
        assertThrows(UnsatisfiedLinkError::class.java) {
            WintunAdapterLease.openOrCreate("Ozero", "VPN", true, mutex) { throw UnsatisfiedLinkError() }
        }
        assertEquals(listOf("lock", "unlock"), api.calls)
        api.calls.clear()
        assertThrows(WintunException::class.java) {
            WintunAdapterLease.openOrCreate("Ozero", "VPN", true, mutex) { api }
        }
        assertEquals(listOf("lock", "open", "create", "close-library", "unlock"), api.calls)
    }

    private fun tunnel(api: FakeWintunApi) = WintunTunnel(
        api = api,
        adapter = ADAPTER,
        session = SESSION,
        config = WintunConfig(adapterName = "OzeroTest"),
    )

    private class FakeWintunApi : WintunApi {
        val calls = mutableListOf<String>()
        val awaitTimeouts = mutableListOf<Int>()
        val sentPackets = mutableListOf<ByteArray>()
        var receivedPacket: ByteArray? = null
        var awaitResult = false
        var awaitHook: (() -> Unit)? = null
        var sendFailure: Throwable? = null
        var endFailure: Throwable? = null
        var closeAdapterFailure: Throwable? = null
        var closeLibraryFailure: Throwable? = null

        var existingAdapter = false
        var canCreate = true
        var canStart = true
        var windowsError: Int? = null

        override fun openAdapter(name: String): Pointer? {
            assertEquals("Ozero", name)
            calls += "open"
            return ADAPTER.takeIf { existingAdapter }
        }

        override fun createAdapter(name: String, type: String): Pointer? {
            assertEquals("Ozero", name)
            calls += "create"
            return ADAPTER.takeIf { canCreate }
        }

        override fun startSession(adapter: Pointer, capacity: Long): Pointer? {
            assertSame(ADAPTER, adapter)
            assertEquals(WintunConfig.DEFAULT_PACKET_RING_CAPACITY, capacity)
            calls += "start"
            return SESSION.takeIf { canStart }
        }

        override fun receive(session: Pointer): ByteArray? = receivedPacket?.copyOf()

        override fun send(session: Pointer, bytes: ByteArray) {
            sendFailure?.let { throw it }
            sentPackets += bytes.copyOf()
        }

        override fun awaitPacket(session: Pointer, timeoutMs: Int): Boolean {
            awaitTimeouts += timeoutMs
            awaitHook?.invoke()
            return awaitResult
        }

        override fun endSession(session: Pointer) {
            calls += "end-session"
            endFailure?.let { throw it }
        }

        override fun closeAdapter(adapter: Pointer) {
            calls += "close-adapter"
            closeAdapterFailure?.let { throw it }
        }

        override fun failure(message: String) = WintunException(message, windowsError)

        override fun close() {
            calls += "close-library"
            closeLibraryFailure?.let { throw it }
        }
    }

    private companion object {
        val ADAPTER = Pointer.createConstant(0x1000)
        val SESSION = Pointer.createConstant(0x2000)
    }
}

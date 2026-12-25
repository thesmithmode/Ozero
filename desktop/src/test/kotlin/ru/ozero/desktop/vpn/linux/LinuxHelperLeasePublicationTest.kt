package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.vpn.routing.RoutePlan

@EnabledOnOs(OS.LINUX)
class LinuxHelperLeasePublicationTest {
    private fun LinuxTelegramUnderlayRelay.startRelay() =
        startWarpFullEgress("12345678-1234-4234-8234-123456789abc", "ozero-warp", false)

    private val plan = RoutePlan(
        interfaceName = "ozero-warp",
        fwmark = 438,
        tunnelRoutes = emptyList(),
        bypassRoutes = listOf("192.0.2.1/32"),
        egressOnly = true,
    )

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `Linux providers refuse stale configuration on another platform before invoking the helper`() {
        val os = System.getProperty("os.name")
        val relay =
            LinuxTelegramUnderlayRelay({
                error("unexpected uid lookup")
            }, { _, _ -> error("unexpected Stop") }) { _, _, _, _ ->
                error("unexpected relay startup")
            }
        val warp = LinuxWarpSessionProvider(
            startLease = { _, _, _, _ -> error("unexpected WARP startup") },
            stopLease = { _, _ -> error("unexpected cleanup") },
        )
        LinuxDesktopVpnRuntime(engineFactory = { error("unexpected engine startup") }).use { runtime ->
            try {
                System.setProperty("os.name", "Windows 11")
                assertThrows(IllegalArgumentException::class.java) { relay.startRelay() }
                assertThrows(IllegalArgumentException::class.java) { startWarp(warp) }
                val failure = assertThrows(IllegalStateException::class.java) { runtime.connect("byedpi", "{}") }
                assertEquals("Linux desktop VPN runtime can only run on Linux", failure.message)
                assertFalse(runtime.availableEngines().single().available)
                assertTrue(runtime.startupCleanupComplete)
                assertNull(runtime.engineState)
                assertNull(runtime.failure)
            } finally {
                System.setProperty("os.name", os)
            }
        }
    }

    @Test
    fun `relay validates owner and parent before asking the helper to start`() {
        val parent = "12345678-1234-4234-8234-123456789abc"
        var attempts = 0
        fun relay(uid: Long) = LinuxTelegramUnderlayRelay({
            uid
        }, { _, _ -> error("unexpected Stop") }) { id, _, _, _ ->
            attempts++
            val ready = LinuxHelperReady("READY", port = 443, token = ByteArray(32))
            LinuxHelperSessionLease(id, ready, CompletableFuture()) {}
        }
        assertThrows(IOException::class.java) { relay(4_294_967_296L).startRelay().close() }
        assertThrows(IOException::class.java) {
            relay(1000L).startWarpFullEgress(parent.uppercase(), "ozero", false).close()
        }
        assertThrows(IOException::class.java) { relay(1000L).startWarpFullEgress(parent, "eth0", false).close() }
        assertEquals(0, attempts)
        relay(4_294_967_295L).startWarpFullEgress(parent, "Ozero-123456789", false).close()
        assertEquals(1, attempts)
    }

    @Test
    fun `WARP rejects process and relay metadata before publishing a tunnel`() {
        for (metadata in listOf(
            LinuxHelperReady("READY", pid = 123),
            LinuxHelperReady("READY", port = 12345),
            LinuxHelperReady("READY", token = ByteArray(32) { 42 }),
        )) {
            var stops = 0
            val provider = LinuxWarpSessionProvider(
                startLease = { id, _, _, _ ->
                    LinuxHelperSessionLease(id, metadata, CompletableFuture()) {
                        stops++
                        metadata.token?.let { assertArrayEquals(ByteArray(32), it) }
                    }
                },
                stopLease = { _, _ -> error("unexpected retry") },
            )
            val failure = assertThrows(IOException::class.java) { startWarp(provider) }
            assertEquals("Linux WARP helper returned invalid readiness metadata.", failure.message)
            assertTrue(failure.suppressed.isEmpty())
            assertEquals(1, stops)
            assertNull(provider.takePendingCleanupSession())
        }
    }

    @Test
    fun `TGWSS wipes credentials before stopping a lease with partial or conflicting metadata`() {
        for (metadata in listOf(
            LinuxHelperReady("WAIT", port = 12345),
            LinuxHelperReady("READY"),
            LinuxHelperReady("READY", pid = 123, port = 12345),
            LinuxHelperReady("READY", port = 65536),
        )) {
            val token = ByteArray(32) { 42 }
            val rollback = IOException("stop rejected")
            val relay = LinuxTelegramUnderlayRelay({ 1000L }, { _, _ -> error("unexpected Stop") }) { id, _, _, _ ->
                LinuxHelperSessionLease(id, metadata.copy(token = token), CompletableFuture()) {
                    assertArrayEquals(ByteArray(32), token)
                    throw rollback
                }
            }
            val failure = assertThrows(IOException::class.java) { relay.startRelay() }
            assertSame(rollback, failure.suppressed.single())
            assertArrayEquals(ByteArray(32), token)
        }
    }

    @Test
    fun `WARP exit after readiness retains the same lease across interrupted and successful cleanup`() {
        val actions = mutableListOf<String>()
        val failedStop = IOException("stop rejected")
        val interruptedStop = LinuxHelperBrokerException("stop interrupted", InterruptedException())
        var assignedId = ""
        val provider = LinuxWarpSessionProvider(
            startLease = { id, request, timeout, _ ->
                assignedId = id
                assertEquals("warp", request.getString("mode"))
                assertEquals(120_000L, timeout)
                LinuxHelperSessionLease(id, LinuxHelperReady("READY"), CompletableFuture.completedFuture(17)) {
                    actions += "rollback:$id"
                    throw failedStop
                }
            },
            stopLease = { id, timeout ->
                assertEquals(120_000L, timeout)
                actions += "retry:$id"
                if (actions.size == 2) throw interruptedStop
            },
        )

        val startup = assertThrows(IOException::class.java) { startWarp(provider) }
        assertEquals("Linux WARP helper exited after startup.", startup.message)
        assertSame(failedStop, startup.suppressed.single())
        val pending = requireNotNull(provider.takePendingCleanupSession())
        try {
            val failure = assertThrows(IOException::class.java) { pending.close() }
            assertSame(interruptedStop, failure.cause)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        requireNotNull(provider.takePendingCleanupSession()).close()
        assertNull(provider.takePendingCleanupSession())
        assertEquals(listOf("rollback:$assignedId", "retry:$assignedId", "retry:$assignedId"), actions)
    }

    @Test
    fun `TGWSS rejects malformed or already exited leases and wipes credentials before rollback`() {
        for ((size, exited) in listOf(31 to false, 33 to false, 32 to true)) {
            val token = ByteArray(size) { 42 }
            val signal = CompletableFuture<Int>()
            if (exited) signal.complete(9)
            val rollback = IOException("stop rejected")
            val timeouts = mutableListOf<Long>()
            val relay =
                LinuxTelegramUnderlayRelay({ 1000L }, { _, _ -> error("unexpected Stop") }) { id, request, _, _ ->
                    assertEquals(1000L, request.getLong("ownerUid"))
                    val ready = LinuxHelperReady("READY", port = 12345, token = token)
                    LinuxHelperSessionLease(id, ready, signal) { timeout ->
                        timeouts += timeout
                        assertArrayEquals(ByteArray(size), token)
                        throw rollback
                    }
                }
            val failure = assertThrows(IOException::class.java) { relay.startRelay() }
            assertEquals("Linux TGWSS helper returned invalid readiness metadata", failure.message)
            assertSame(rollback, failure.suppressed.single())
            assertEquals(listOf(120_000L), timeouts)
            assertArrayEquals(ByteArray(size), token)
        }
    }

    @Test
    fun `TGWSS preserves exact cleanup identity when startup is uncommitted or READY is invalid`() {
        for (preReady in listOf(true, false)) {
            val attempted = mutableListOf<String>()
            val retried = mutableListOf<String>()
            val token = ByteArray(32) { 42 }
            val rollback = IOException("cleanup incomplete")
            val relay = LinuxTelegramUnderlayRelay(
                ownerUid = { 1000L },
                stopLease = { id, timeout ->
                    assertEquals(120_000L, timeout)
                    retried += id
                    if (retried.size == 1) throw rollback
                },
            ) { id, _, _, retain ->
                attempted += id
                if (preReady) {
                    retain(id)
                    throw IOException("no READY")
                }
                LinuxHelperSessionLease(
                    id, LinuxHelperReady("WAIT", port = 12345, token = token), CompletableFuture(),
                ) {
                    assertArrayEquals(ByteArray(32), token)
                    throw rollback
                }
            }
            val failure = assertThrows(LinuxTelegramRelayStartupFailure::class.java) { relay.startRelay() }
            if (!preReady) assertSame(rollback, failure.suppressed.single())
            assertSame(rollback, assertThrows(IOException::class.java) { failure.pendingCleanup.close() })
            failure.pendingCleanup.close()
            assertEquals(listOf(attempted.single(), attempted.single()), retried)
        }
    }

    @Test
    fun `provider interruptions restore caller status and other failures retain their cause privately`() {
        val interrupted = InterruptedException("interrupted")
        val failed = IllegalStateException("private profile data")
        for (cause in listOf(interrupted, failed)) {
            val warp = LinuxWarpSessionProvider(
                startLease = { _, _, _, _ -> throw cause },
                stopLease = { _, _ -> error("no lease to stop") },
            )
            val relay =
                LinuxTelegramUnderlayRelay({
                    1000L
                }, { _, _ -> error("unexpected Stop") }) { _, _, _, _ -> throw cause }
            for (start in listOf<() -> Unit>({ startWarp(warp) }, { relay.startRelay() })) {
                try {
                    val failure = assertThrows(IOException::class.java) { start() }
                    assertSame(cause, failure.cause)
                    assertFalse(failure.message.orEmpty().contains("private profile data"))
                    assertEquals(cause === interrupted, Thread.currentThread().isInterrupted)
                } finally {
                    Thread.interrupted()
                }
            }
            assertNull(warp.takePendingCleanupSession())
        }
    }

    private fun startWarp(provider: LinuxWarpSessionProvider) {
        provider.start("[Interface]", plan, listOf("192.0.2.53"))
    }
}

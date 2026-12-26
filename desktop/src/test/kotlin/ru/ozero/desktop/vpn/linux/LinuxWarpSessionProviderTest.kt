package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RoutePlan

class LinuxWarpSessionProviderTest {
    @Test
    fun `cancellation while encoding WARP DNS skips authorization and cleanup`() {
        assumeLinuxX64()
        val cancelRequested = AtomicBoolean()
        val cancellingDns = object : AbstractList<String>() {
            override val size = 1
            override fun get(index: Int): String {
                cancelRequested.set(true)
                return dnsServers[index]
            }
        }
        var launches = 0
        LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches++
                LinuxHelperSessionBrokerTest.FakeBrokerProcess()
            },
            expectedUid = { 1000L },
        ).use { client ->
            LinuxHelperSessionBroker.installClientForPackageSmoke(client).use {
                val provider = LinuxWarpSessionProvider(cancelRequested)
                val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                    provider.start(profile, plan(), cancellingDns)
                }
                assertTrue(failure.cause is CancellationException)
                assertTrue(failure.helperDidNotRun)
                assertFalse(failure.discardBroker)
                assertFalse(provider.cancelPendingStart())
                assertEquals(null, provider.takePendingCleanupSession())
                assertEquals(0, launches)
            }
        }
    }

    @Test
    fun `real Linux session leaves response reader free during exit cleanup`() {
        val reader = Executors.newSingleThreadExecutor()
        val exit = CompletableFuture<Int>()
        val lease = LinuxHelperSessionLease("warp", LinuxHelperReady("READY"), exit) { }
        val session = LinuxWarpSessionProvider.LinuxWarpSession(lease)
        val cleaned = CompletableFuture<Int>()
        try {
            session.observeExit { code, failure ->
                try {
                    if (failure != null) throw failure
                    reader.submit {}.get(2, TimeUnit.SECONDS)
                    cleaned.complete(requireNotNull(code))
                } catch (error: Throwable) {
                    cleaned.completeExceptionally(error)
                }
            }
            reader.submit { exit.complete(17) }.get(2, TimeUnit.SECONDS)
            assertEquals(17, cleaned.get(2, TimeUnit.SECONDS))
            assertSame(exit, session.onExit)
        } finally {
            reader.shutdownNow()
        }
    }

    @Test
    fun `already completed Linux session reports failure synchronously`() {
        val failure = IOException("helper failed")
        val exit = CompletableFuture<Int>().apply { completeExceptionally(failure) }
        val lease = LinuxHelperSessionLease("warp", LinuxHelperReady("READY"), exit) { }
        val session = LinuxWarpSessionProvider.LinuxWarpSession(lease)
        var observed: Throwable? = null
        session.observeExit { _, error -> observed = error }
        assertSame(failure, observed)
    }

    @Test
    fun `provider serializes WARP profile plan and DNS and exposes idempotent lease lifecycle`() {
        assumeLinuxX64()
        val process = LinuxHelperSessionBrokerTest.FakeBrokerProcess()
        val installed = InstalledBroker(process)
        var leaseId: String? = null
        var session: LinuxWarpSessionProvider.LinuxWarpSession? = null
        try {
            val active = LinuxWarpSessionProvider().start(profile, plan(), dnsServers)
            session = active
            val request = requests(process).single()
            leaseId = request.getString("leaseId")
            val payload = request.getJSONObject("payload")

            assertEquals("start", request.getString("operation"))
            assertEquals(1, payload.getInt("version"))
            assertEquals("warp", payload.getString("mode"))
            assertEquals("ozero-warp", payload.getString("interfaceName"))
            assertEquals(438, payload.getInt("fwmark"))
            assertEquals(profile, payload.getString("profile"))
            assertEquals(
                dnsServers,
                payload.getJSONArray("dnsServers").let { array ->
                    (0 until array.length()).map(array::getString)
                }
            )
            assertTrue(active.peerHandshakeConfirmed)
            assertTrue(active.isAlive())
            assertFalse(active.onExit.toCompletableFuture().isDone)

            active.close()
            active.close()
            assertFalse(active.isAlive())
            assertEquals(listOf("start", "stop"), requests(process).map { it.getString("operation") })
        } finally {
            runCatching { session?.close() }
            clearBrokerLease(leaseId)
            installed.close()
        }
    }

    @Test
    fun `provider rejects invalid route mark profile and DNS bounds without launching helper`() {
        assumeLinuxX64()
        var launches = 0
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches++
                LinuxHelperSessionBrokerTest.FakeBrokerProcess()
            },
            expectedUid = { 1000L },
        )
        val installed = LinuxHelperSessionBroker.installClientForPackageSmoke(client)
        try {
            val provider = LinuxWarpSessionProvider()
            assertFalse(provider.cancelPendingStart())
            assertThrows(IllegalArgumentException::class.java) {
                provider.start(profile, plan().copy(fwmark = 439), dnsServers)
            }
            assertThrows(IllegalArgumentException::class.java) {
                provider.start(profile, plan().copy(interfaceName = "eth0"), dnsServers)
            }
            assertThrows(IllegalArgumentException::class.java) {
                provider.start(profile, plan().copy(fwmark = null), dnsServers)
            }
            assertThrows(IllegalArgumentException::class.java) { provider.start(" ", plan(), dnsServers) }
            assertThrows(IllegalArgumentException::class.java) { provider.start(profile, plan(), emptyList()) }
            assertThrows(IllegalArgumentException::class.java) {
                provider.start(profile, plan(), List(9) { "1.1.1.1" })
            }
            assertThrows(IllegalArgumentException::class.java) {
                provider.start("x".repeat(65_537), plan(), dnsServers)
            }
            assertEquals(0, launches)
        } finally {
            client.close()
            installed.close()
        }
    }

    @Test
    fun `invalid readiness retains one retryable cleanup after a single stop failure`() {
        assumeLinuxX64()
        val process = LinuxHelperSessionBrokerTest.FakeBrokerProcess(
            startResultOverride = JSONObject().put("ready", "READY WITH EXTRA DATA"),
            stopFailureCount = 1,
        )
        val installed = InstalledBroker(process)
        var leaseId: String? = null
        val provider = LinuxWarpSessionProvider()
        try {
            val failure = assertThrows(IOException::class.java) { provider.start(profile, plan(), dnsServers) }
            leaseId = requests(process).first().getString("leaseId")
            assertEquals("Linux WARP helper returned invalid readiness metadata.", failure.message)
            assertEquals(1, failure.suppressed.size)
            val pending = provider.takePendingCleanupSession()
            assertTrue(pending != null)
            pending!!.close()
            assertEquals(listOf("start", "stop", "stop"), requests(process).map { it.getString("operation") })
            assertEquals(null, provider.takePendingCleanupSession())
        } finally {
            clearBrokerLease(leaseId)
            installed.close()
        }
    }

    @Test
    fun `pending cleanup retains every failed startup lease`() {
        assumeLinuxX64()
        val process = LinuxHelperSessionBrokerTest.FakeBrokerProcess(
            startResultOverride = JSONObject().put("ready", "READY WITH EXTRA DATA"),
            stopFailureCount = 3,
        )
        val installed = InstalledBroker(process)
        val provider = LinuxWarpSessionProvider()
        try {
            val firstFailure = assertThrows(IOException::class.java) { provider.start(profile, plan(), dnsServers) }
            val secondFailure = assertThrows(IOException::class.java) { provider.start(profile, plan(), dnsServers) }
            assertEquals(1, firstFailure.suppressed.size)
            assertEquals(1, secondFailure.suppressed.size)

            val pending = provider.takePendingCleanupSession()
            assertTrue(pending != null)
            assertThrows(IOException::class.java) { pending!!.close() }
            val retry = provider.takePendingCleanupSession()
            assertTrue(retry != null)
            retry!!.close()

            val operations = requests(process)
            assertEquals(
                listOf("start", "stop", "start", "stop", "stop", "stop", "stop"),
                operations.map { it.getString("operation") },
            )
            val startedLeaseIds = operations.filter { it.getString("operation") == "start" }
                .map { it.getString("leaseId") }
                .distinct()
            assertEquals(2, startedLeaseIds.size)
            assertEquals(null, provider.takePendingCleanupSession())
        } finally {
            installed.close()
        }
    }

    @Test
    fun `cleanup retries preserve both failed leases and aggregate stop failures in acquisition order`() {
        assumeLinuxX64()
        val process = LinuxHelperSessionBrokerTest.FakeBrokerProcess(
            startResultOverride = JSONObject().put("ready", "INVALID"),
            stopFailureCount = 4,
        )
        InstalledBroker(process).use {
            val provider = LinuxWarpSessionProvider()
            try {
                repeat(2) {
                    val failure = assertThrows(IOException::class.java) { provider.start(profile, plan(), dnsServers) }
                    assertTrue(failure.suppressed.single() is LinuxHelperBrokerException)
                }
                val cleanup = requireNotNull(provider.takePendingCleanupSession())
                val retryFailure = assertThrows(IOException::class.java) { cleanup.close() }
                val primary = requireNotNull(retryFailure.cause)
                assertTrue(primary is LinuxHelperBrokerException)
                assertTrue(primary.suppressed.single() is LinuxHelperBrokerException)

                requireNotNull(provider.takePendingCleanupSession()).close()
                assertEquals(null, provider.takePendingCleanupSession())
                val frames = requests(process)
                val starts = frames.filter { it.getString("operation") == "start" }.map { it.getString("leaseId") }
                val stops = frames.filter { it.getString("operation") == "stop" }.map { it.getString("leaseId") }
                assertEquals(2, starts.distinct().size)
                assertEquals(starts + starts + starts, stops)
            } finally {
                repeat(4) { runCatching { provider.takePendingCleanupSession()?.close() } }
            }
        }
    }

    @Test
    fun `live session retries interrupted and rejected stops without losing its helper exit signal`() {
        listOf(InterruptedException(), IOException(), null).forEach { cause ->
            val failure = LinuxHelperBrokerException("stop failed", cause)
            val exit = CompletableFuture<Int>()
            val timeouts = mutableListOf<Long>()
            val lease = LinuxHelperSessionLease("warp", LinuxHelperReady("READY"), exit) { timeout ->
                timeouts += timeout
                if (timeouts.size == 1) throw failure
                exit.complete(19)
            }
            val session = LinuxWarpSessionProvider.LinuxWarpSession(lease)
            try {
                val error = assertThrows(IOException::class.java) { session.close() }
                assertSame(failure, error.cause)
                assertEquals(cause is InterruptedException, Thread.currentThread().isInterrupted)
                assertTrue(session.isAlive())
                assertSame(exit, session.onExit)
            } finally {
                Thread.interrupted()
            }

            session.close()
            session.close()
            assertFalse(session.isAlive())
            assertEquals(19, session.onExit.toCompletableFuture().getNow(-1))
            assertEquals(listOf(120_000L, 120_000L), timeouts)
        }
    }

    private fun requests(process: LinuxHelperSessionBrokerTest.FakeBrokerProcess): List<JSONObject> =
        process.requestBytes.toByteArray().toString(Charsets.UTF_8)
            .lineSequence()
            .filter(String::isNotBlank)
            .map(::JSONObject)
            .toList()

    private fun clearBrokerLease(leaseId: String?) {
        leaseId?.let { runCatching { LinuxHelperSessionBroker.stop(it) } }
    }

    private fun assumeLinuxX64() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        assumeTrue(System.getProperty("os.arch") in setOf("amd64", "x86_64"))
    }

    private class InstalledBroker(process: LinuxHelperSessionBrokerTest.FakeBrokerProcess) : AutoCloseable {
        private val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
        )
        private val installed = LinuxHelperSessionBroker.installClientForPackageSmoke(client)

        override fun close() {
            try {
                client.close()
            } finally {
                installed.close()
            }
        }
    }

    private fun plan() = RoutePlan(
        interfaceName = "ozero-warp",
        fwmark = 438,
        tunnelRoutes = emptyList(),
        bypassRoutes = listOf("198.51.100.8/32"),
        egressOnly = true,
    )

    private companion object {
        const val profile = "[Interface]\nPrivateKey = test-key\n"
        val dnsServers = listOf("1.1.1.1", "2606:4700:4700::1111")
    }
}

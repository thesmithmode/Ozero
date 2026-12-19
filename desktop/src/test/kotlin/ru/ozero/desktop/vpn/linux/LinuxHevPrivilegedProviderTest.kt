package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.util.concurrent.CompletableFuture
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedStartRequest
import ru.ozero.desktop.vpn.forwarder.HevRuntimePlatform
import ru.ozero.desktop.vpn.forwarder.HevRuntimeResolver
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.forwarder.HevSocksUdpMode
import ru.ozero.desktop.vpn.forwarder.SocksEndpoint

class LinuxHevPrivilegedProviderTest {
    @Test
    fun `HEV rejects relay fields and clears leaked credentials before stopping`() {
        assumeLinuxX64()
        for (metadata in listOf(
            LinuxHelperReady("READY", port = 12345),
            LinuxHelperReady("READY", token = ByteArray(32) { 42 }),
        )) {
            var stops = 0
            val provider = LinuxHevPrivilegedProvider { id, _, _ ->
                LinuxHelperSessionLease(id, metadata, CompletableFuture()) {
                    stops++
                    metadata.token?.let { assertArrayEquals(ByteArray(32), it) }
                }
            }
            val failure = assertThrows(IOException::class.java) { provider.start(validRequest()) }
            assertEquals("Ozero Linux privilege helper returned an invalid readiness response", failure.message)
            assertTrue(failure.suppressed.isEmpty())
            assertEquals(1, stops)
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `a prepared Linux request cannot be used on another platform`() {
        assumeLinuxX64()
        val request = validRequest()
        val os = System.getProperty("os.name")
        val provider = LinuxHevPrivilegedProvider { _, _, _ -> error("Unexpected helper launch") }
        try {
            System.setProperty("os.name", "Windows 11")
            val error = assertThrows(IllegalStateException::class.java) { provider.start(request) }
            assertEquals("Linux HEV privileged provider can only run on Linux", error.message)
        } finally {
            System.setProperty("os.name", os)
        }
    }

    @Test
    fun `foreign runtime is rejected before any helper operation`() {
        assumeLinuxX64()
        val request = validRequest()
        val foreign = request.copy(
            runtime = request.runtime.copy(
                platform = HevRuntimePlatform.WINDOWS_X86_64,
                version = "2.20.0",
                wintunDllSha256 = "a".repeat(64),
            ),
            socketMark = null,
        )
        var launches = 0
        LinuxHelperSessionBrokerClient(launchBroker = {
            launches++
            error("Unexpected helper launch")
        }).use { client ->
            LinuxHelperSessionBroker.installClientForPackageSmoke(client).use {
                assertThrows(IllegalArgumentException::class.java) { LinuxHevPrivilegedProvider().start(foreign) }
                assertEquals(0, launches)
            }
        }
    }

    @Test
    fun `HEV launch failure preserves the original cause and leaves no pending start`() {
        assumeLinuxX64()
        val cause = IOException("helper unavailable")
        LinuxHelperSessionBrokerClient(launchBroker = { throw cause }).use { client ->
            LinuxHelperSessionBroker.installClientForPackageSmoke(client).use {
                val provider = LinuxHevPrivilegedProvider()
                val failure = assertThrows(LinuxHelperBrokerException::class.java) { provider.start(validRequest()) }
                assertTrue(failure.helperDidNotRun)
                assertEquals(cause, failure.cause)
                assertFalse(provider.cancelPendingStart())
            }
        }
    }

    @Test
    fun `provider serializes its bounded request and exposes the lease lifecycle`() {
        assumeLinuxX64()
        val process = LinuxHelperSessionBrokerTest.FakeBrokerProcess()
        val broker = InstalledBroker(process)
        val provider = LinuxHevPrivilegedProvider()
        var leaseId: String? = null
        var handle: HevProcessHandle? = null

        try {
            val activeHandle = provider.start(validRequest())
            handle = activeHandle
            val startRequest = requests(process).single()
            val startedLeaseId = startRequest.getString("leaseId")
            leaseId = startedLeaseId
            val payload = requireNotNull(startRequest.optJSONObject("payload"))
            val runtime = HevRuntimeResolver.current()

            assertEquals("start", startRequest.getString("operation"))
            assertEquals(1, payload.getInt("version"))
            assertEquals("hev", payload.getString("mode"))
            assertEquals(runtime.version, payload.getString("runtimeVersion"))
            assertEquals(HevRuntimePlatform.LINUX_X86_64.name, payload.getString("runtimePlatform"))
            assertEquals(runtime.executableSha256, payload.getString("runtimeSha256"))
            assertEquals("127.0.0.1", payload.getString("socksHost"))
            assertEquals(1080, payload.getInt("socksPort"))
            assertEquals("ozero", payload.getString("interfaceName"))
            assertEquals("198.18.0.1", payload.getString("ipv4Address"))
            assertEquals("fc00::1", payload.getString("ipv6Address"))
            assertEquals(1500, payload.getInt("mtu"))
            assertEquals("udp", payload.getString("udpMode"))
            assertEquals(438, payload.getInt("fwmark"))
            assertEquals("proxy-user", payload.getString("socksUsername"))
            assertEquals("proxy-password", payload.getString("socksPassword"))
            assertTrue(activeHandle.isAlive())
            assertFalse(activeHandle.awaitExit(1))
            assertFalse(provider.cancelPendingStart())

            process.send(
                JSONObject()
                    .put("event", "exit")
                    .put("leaseId", startedLeaseId)
                    .put("exitCode", 23),
            )

            assertTrue(activeHandle.awaitExit(2_000))
            assertFalse(activeHandle.isAlive())
            assertEquals(23, activeHandle.exitCodeOrNull())
            activeHandle.close()
            activeHandle.close()
            assertEquals(2, process.requestCount.get())
        } finally {
            runCatching { handle?.close() }
            clearBrokerLease(leaseId)
            broker.close()
        }
    }

    @Test
    fun `provider rejects mismatched packaged runtime before launching a broker`() {
        assumeLinuxX64()
        val launches = intArrayOf(0)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches[0]++
                LinuxHelperSessionBrokerTest.FakeBrokerProcess()
            },
            expectedUid = { 1000L },
        )
        val installed = LinuxHelperSessionBroker.installClientForPackageSmoke(client)
        val runtime = HevRuntimeResolver.current()
        val mismatchedHash = if (runtime.executableSha256.startsWith("0")) "1" else "0"
        val invalidRequest = validRequest().copy(
            runtime = runtime.copy(executableSha256 = mismatchedHash.repeat(64)),
        )

        try {
            assertThrows(IllegalArgumentException::class.java) {
                LinuxHevPrivilegedProvider().start(invalidRequest)
            }
            assertEquals(0, launches[0])
        } finally {
            client.close()
            installed.close()
        }
    }

    @Test
    fun `provider rejects unsafe ports and tunnel addresses before launching a broker`() {
        assumeLinuxX64()
        assertThrows(IllegalArgumentException::class.java) {
            HevSocksTunnelConfig(ipv6Address = "fe80::1%1")
        }
        val launches = intArrayOf(0)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches[0]++
                LinuxHelperSessionBrokerTest.FakeBrokerProcess()
            },
            expectedUid = { 1000L },
        )
        val installed = LinuxHelperSessionBroker.installClientForPackageSmoke(client)
        val invalidRequests = listOf(
            validRequest().copy(
                proxyEndpoint = ru.ozero.desktop.vpn.forwarder.SocksEndpoint("127.0.0.1", 1023),
            ),
            validRequest().copy(tunnel = HevSocksTunnelConfig(ipv4Address = "0.0.0.0")),
            validRequest().copy(tunnel = HevSocksTunnelConfig(ipv4Address = "127.0.0.1")),
            validRequest().copy(tunnel = HevSocksTunnelConfig(ipv4Address = "224.0.0.1")),
            validRequest().copy(tunnel = HevSocksTunnelConfig(ipv6Address = "::")),
            validRequest().copy(tunnel = HevSocksTunnelConfig(ipv6Address = "::1")),
            validRequest().copy(tunnel = HevSocksTunnelConfig(ipv6Address = "ff02::1")),
        )

        try {
            invalidRequests.forEach { request ->
                assertThrows(IllegalArgumentException::class.java) {
                    LinuxHevPrivilegedProvider().start(request)
                }
            }
            assertEquals(0, launches[0])
        } finally {
            client.close()
            installed.close()
        }
    }

    @Test
    fun `invalid readiness response is stopped before provider start returns`() {
        assumeLinuxX64()
        val process = LinuxHelperSessionBrokerTest.FakeBrokerProcess(
            startResultOverride = JSONObject().put("ready", "READY WITH EXTRA DATA"),
        )
        val broker = InstalledBroker(process)
        var leaseId: String? = null

        try {
            val failure = assertThrows(IOException::class.java) {
                LinuxHevPrivilegedProvider().start(validRequest())
            }
            val requests = requests(process)
            leaseId = requests.first().getString("leaseId")

            assertTrue(failure.message.orEmpty().contains("invalid readiness response"))
            assertEquals(listOf("start", "stop"), requests.map { it.getString("operation") })
            LinuxHelperSessionBroker.stop(requireNotNull(leaseId))
            assertEquals(2, process.requestCount.get())
        } finally {
            clearBrokerLease(leaseId)
            broker.close()
        }
    }

    @Test
    fun `failed lease close remains retryable until helper confirms stop`() {
        assumeLinuxX64()
        val process = LinuxHelperSessionBrokerTest.FakeBrokerProcess(stopFailureCount = 1)
        val broker = InstalledBroker(process)
        var leaseId: String? = null
        var handle: HevProcessHandle? = null

        try {
            val activeHandle = LinuxHevPrivilegedProvider().start(validRequest())
            handle = activeHandle
            leaseId = requests(process).single().getString("leaseId")

            assertThrows(IOException::class.java) { activeHandle.close() }
            assertTrue(activeHandle.isAlive())
            assertEquals(2, process.requestCount.get())
            activeHandle.close()

            assertFalse(activeHandle.isAlive())
            assertEquals(3, process.requestCount.get())
        } finally {
            runCatching { handle?.close() }
            clearBrokerLease(leaseId)
            broker.close()
        }
    }

    @Test
    fun `IPv4 only anonymous TCP tunnel accepts loopback port limits and omits credential fields`() {
        assumeLinuxX64()
        val process = LinuxHelperSessionBrokerTest.FakeBrokerProcess()
        InstalledBroker(process).use {
            val provider = LinuxHevPrivilegedProvider()
            val endpoints = listOf(SocksEndpoint("::1", 1024), SocksEndpoint("127.255.255.254", 65_535))
            endpoints.forEach { endpoint ->
                val request = validRequest().copy(
                    proxyEndpoint = endpoint,
                    tunnel = HevSocksTunnelConfig(ipv6Address = null, udpMode = HevSocksUdpMode.TCP),
                    socksCredentials = null,
                )

                provider.start(request).use { handle ->
                    val payload = requests(process).last().getJSONObject("payload")
                    assertEquals(endpoint.host, payload.getString("socksHost"))
                    assertEquals(endpoint.port, payload.getInt("socksPort"))
                    assertEquals("tcp", payload.getString("udpMode"))
                    assertTrue(payload.has("ipv6Address") && payload.isNull("ipv6Address"))
                    assertFalse(payload.has("socksUsername"))
                    assertFalse(payload.has("socksPassword"))
                    assertTrue(handle.isAlive())
                }
            }

            val frames = requests(process)
            assertEquals(listOf("start", "stop", "start", "stop"), frames.map { it.getString("operation") })
            assertEquals(2, frames.map { it.getString("leaseId") }.distinct().size)
            frames.chunked(2).forEach { pair ->
                assertEquals(pair.first().getString("leaseId"), pair.last().getString("leaseId"))
            }
        }
    }

    @Test
    fun `unexpected process identity triggers rollback preserving stop errors until explicit cleanup`() {
        assumeLinuxX64()
        for (failures in 0..2) {
            val process = LinuxHelperSessionBrokerTest.FakeBrokerProcess(
                startResultOverride = JSONObject().put("ready", "READY").put("pid", 27),
                stopFailureCount = failures,
            )
            InstalledBroker(process).use {
                try {
                    assertIdentityRollbackKeepsLease(process, failures)
                } finally {
                    clearBrokerLease(requests(process).firstOrNull()?.getString("leaseId"))
                }
            }
        }
    }

    private fun assertIdentityRollbackKeepsLease(
        process: LinuxHelperSessionBrokerTest.FakeBrokerProcess,
        failures: Int,
    ) {
        val error = assertThrows(IOException::class.java) {
            LinuxHevPrivilegedProvider().start(validRequest())
        }
        if (failures == 0) {
            assertTrue(error.message.orEmpty().contains("invalid readiness response"))
        } else {
            assertTrue(error is LinuxHelperBrokerException)
        }
        assertEquals(if (failures == 2) 1 else 0, error.suppressed.size)
        val frames = requests(process)
        assertEquals(if (failures == 0) 2 else 3, frames.size)
        val leaseId = frames.first().getString("leaseId")
        LinuxHelperSessionBroker.stop(leaseId)
        LinuxHelperSessionBroker.stop(leaseId)
        val completed = requests(process)
        assertEquals(
            listOf("start") + List(failures + 1) { "stop" },
            completed.map { it.getString("operation") },
        )
        assertTrue(completed.all { it.getString("leaseId") == leaseId })
    }

    @Test
    fun `exit between broker readiness and handle publication preserves failed cleanup`() {
        assumeLinuxX64()
        for (exit in listOf(CompletableFuture.completedFuture(9), CompletableFuture.failedFuture<Int>(IOException()))) {
            val cleanup = IOException("lease cleanup failed")
            val timeouts = mutableListOf<Long>()
            val provider = LinuxHevPrivilegedProvider { id, _, _ ->
                LinuxHelperSessionLease(id, LinuxHelperReady(ready = "READY"), exit) { timeout ->
                    timeouts += timeout
                    throw cleanup
                }
            }

            val failure = assertThrows(IOException::class.java) { provider.start(validRequest()) }

            assertEquals("Ozero Linux privilege helper exited after readiness", failure.message)
            assertSame(cleanup, failure.suppressed.single())
            assertEquals(listOf(120_000L), timeouts)
        }
    }

    @Test
    fun `interrupted helper startup restores the caller interrupt flag`() {
        assumeLinuxX64()
        val interruption = InterruptedException("cancelled")
        val provider = LinuxHevPrivilegedProvider { _, _, _ -> throw interruption }
        try {
            val failure = assertThrows(IOException::class.java) { provider.start(validRequest()) }
            assertTrue(Thread.currentThread().isInterrupted)
            assertSame(interruption, failure.cause)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `unexpected startup failures keep credential details out of the public error`() {
        assumeLinuxX64()
        val request = validRequest()
        val password = requireNotNull(request.socksCredentials).password
        val cause = IllegalStateException("invalid socksPassword=$password")
        val provider = LinuxHevPrivilegedProvider { _, _, _ -> throw cause }

        val failure = assertThrows(IOException::class.java) { provider.start(request) }

        assertSame(cause, failure.cause)
        assertFalse(failure.message.orEmpty().contains(password))
        assertEquals("Could not start the Linux HEV tunnel", failure.message)
    }

    private fun validRequest() = HevPrivilegedStartRequest(
        runtime = HevRuntimeResolver.current(),
        proxyEndpoint = ru.ozero.desktop.vpn.forwarder.SocksEndpoint("127.0.0.1", 1080),
        tunnel = HevSocksTunnelConfig(),
        socketMark = 438,
        socksCredentials = SocksCredentials("proxy-user", "proxy-password"),
    )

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
        private val installed = try {
            LinuxHelperSessionBroker.installClientForPackageSmoke(client)
        } catch (failure: Throwable) {
            runCatching { client.close() }.onFailure(failure::addSuppressed)
            throw failure
        }

        override fun close() {
            try {
                client.close()
            } finally {
                installed.close()
            }
        }
    }
}

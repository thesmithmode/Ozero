package ru.ozero.desktop.vpn.linux

import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperSessionBrokerReadinessTest {
    @Test
    fun `nonpositive timeout configuration is rejected for each broker phase`() {
        val launch: () -> Process = { error("Timeout validation must precede launch") }

        val invalidConfigurations: List<() -> LinuxHelperSessionBrokerClient> = listOf(
            { LinuxHelperSessionBrokerClient(launch, authorizationTimeoutMillis = 0) },
            { LinuxHelperSessionBrokerClient(launch, authorizationTimeoutMillis = -1) },
            { LinuxHelperSessionBrokerClient(launch, startupTimeoutMillis = 0) },
            { LinuxHelperSessionBrokerClient(launch, startupTimeoutMillis = -1) },
            { LinuxHelperSessionBrokerClient(launch, defaultRequestTimeoutMillis = 0) },
            { LinuxHelperSessionBrokerClient(launch, defaultRequestTimeoutMillis = -1) },
            { LinuxHelperSessionBrokerClient(launch, shutdownTimeoutMillis = 0) },
            { LinuxHelperSessionBrokerClient(launch, shutdownTimeoutMillis = -1) },
        )
        invalidConfigurations.forEach { create ->
            assertThrows(IllegalArgumentException::class.java) { create() }
        }
    }

    @Test
    fun `invalid start deadlines never prompt for authorization or poison a valid retry`() {
        var launches = 0
        val leaseId = uuid()
        val payload = JSONObject().put("mode", "hev")
        val broker by lazy { FakeBrokerProcess() }
        LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches++
                broker
            },
            expectedUid = { 1000L },
        ).use { client ->
            LinuxHelperSessionBroker.installClientForPackageSmoke(client).use {
                for (timeout in listOf(0L, -1L)) {
                    assertThrows(IllegalArgumentException::class.java) { client.start(leaseId, payload, timeout) }
                    assertThrows(IllegalArgumentException::class.java) {
                        LinuxHelperSessionBroker.start(leaseId, payload, timeout)
                    }
                }
                assertEquals(0, launches)
                val lease = LinuxHelperSessionBroker.start(leaseId, payload, 2_000)
                LinuxHelperSessionBroker.stop(leaseId, 2_000)
                assertEquals(0, lease.exitSignal.getNow(-1))
                assertEquals(1, launches)
                assertEquals(2, broker.requestCount.get())
            }
        }
    }

    @Test
    fun `orphan stop rejects nonpositive request timeout before launching broker`() {
        var launches = 0
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches++
                error("Invalid timeout must precede launch")
            },
            expectedUid = { 1000L },
        )
        try {
            assertThrows(IllegalArgumentException::class.java) {
                client.stopOrphanedLease(uuid(), timeoutMillis = 0)
            }
            assertThrows(IllegalArgumentException::class.java) {
                client.stopOrphanedLease(uuid(), timeoutMillis = -1)
            }
            assertEquals(0, launches)
        } finally {
            client.close()
        }
    }

    @Test
    fun `ready response keeps optional mode metadata bounded and redacts session token`() {
        val token = "A".repeat(43)
        val process = FakeBrokerProcess(
            startResultOverride = JSONObject()
                .put("ready", "READY")
                .put("pid", 42)
                .put("port", 12345)
                .put("token", token),
        )
        val client = newClient(process)

        try {
            val lease = client.start(uuid(), JSONObject().put("mode", "warp-full-egress"))

            assertEquals("READY", lease.ready.ready)
            assertEquals(42L, lease.ready.pid)
            assertEquals(12345, lease.ready.port)
            assertArrayEquals(ByteArray(32), lease.ready.token)
            assertTrue(lease.ready.toString().contains("[redacted]"))
            assertFalse(lease.ready.toString().contains(token))
            lease.stop()
        } finally {
            client.close()
        }

        val genericProcess = FakeBrokerProcess(startResultOverride = JSONObject())
        val genericClient = newClient(genericProcess)
        try {
            val genericLease = genericClient.start(uuid(), JSONObject().put("mode", "routes"))

            assertEquals(null, genericLease.ready.ready)
            assertEquals(null, genericLease.ready.pid)
            assertEquals(null, genericLease.ready.port)
            assertEquals(null, genericLease.ready.token)
            genericLease.stop()
        } finally {
            genericClient.close()
        }
    }

    @Test
    fun `malformed ready metadata rejects start and stops the helper lease before returning`() {
        val invalidResults = listOf(
            JSONObject().put("unexpected", "field") to "unexpected readiness metadata",
            JSONObject().put("ready", 7) to "invalid readiness metadata",
            JSONObject().put("ready", JSONObject.NULL) to "invalid readiness metadata",
            JSONObject().put("pid", "42") to "invalid process identity",
            JSONObject().put("pid", 0) to "invalid process identity",
            JSONObject().put("pid", -42) to "invalid process identity",
            JSONObject().put("pid", 12.5) to "invalid process identity",
            JSONObject().put("port", 0) to "invalid port",
            JSONObject().put("port", -1) to "invalid port",
            JSONObject().put("port", 65_536) to "invalid port",
            JSONObject().put("port", 4_294_967_296L) to "invalid port",
            JSONObject().put("port", "12345") to "invalid port",
            JSONObject().put("port", 1.5) to "invalid port",
            JSONObject().put("token", JSONObject.NULL) to "invalid session credentials",
            JSONObject().put("token", "invalid") to "invalid session credentials",
            JSONObject().put("token", "A".repeat(42) + "!") to "invalid session credentials",
            JSONObject().put("token", "A".repeat(42) + "B") to "invalid session credentials",
        )

        invalidResults.forEach { (result, expectedMessage) ->
            val process = FakeBrokerProcess(startResultOverride = result)
            val client = newClient(process)
            val leaseId = uuid()

            try {
                val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                    client.start(leaseId, JSONObject().put("mode", "test"))
                }

                assertTrue(failure.message.orEmpty().contains(expectedMessage))
                assertEquals(2, process.requestCount.get())
                val operations = process.requestBytes.toByteArray().toString(Charsets.UTF_8)
                    .lineSequence()
                    .filter(String::isNotBlank)
                    .map { JSONObject(it).getString("operation") }
                    .toList()
                assertEquals(listOf("start", "stop"), operations)
                client.stop(leaseId)
                assertEquals(2, process.requestCount.get())
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `failed lease stop remains retryable until helper confirms cleanup`() {
        val process = FakeBrokerProcess(stopFailureCount = 1)
        val client = newClient(process)
        val lease = client.start(uuid(), JSONObject().put("mode", "hev"))

        try {
            assertThrows(LinuxHelperBrokerException::class.java) { lease.stop() }

            assertFalse(lease.exitSignal.isDone)
            assertEquals(2, process.requestCount.get())
            lease.stop()

            assertEquals(3, process.requestCount.get())
            assertEquals(0, lease.exitSignal.get())
        } finally {
            client.close()
        }
    }

    @Test
    fun `timed out lease stop remains retryable while broker stays available`() {
        val process = FakeBrokerProcess(stopTimeoutCount = 1)
        val client = newClient(process)
        val lease = client.start(uuid(), JSONObject().put("mode", "hev"))

        try {
            assertThrows(LinuxHelperBrokerException::class.java) { lease.stop(timeoutMillis = 25) }

            assertFalse(lease.exitSignal.isDone)
            assertTrue(process.awaitRequestCount(2, 2_000))
            assertEquals(2, process.requestCount.get())
            lease.stop(timeoutMillis = 2_000)

            assertTrue(process.awaitRequestCount(3, 2_000))
            assertEquals(3, process.requestCount.get())
            assertEquals(0, lease.exitSignal.get(2, TimeUnit.SECONDS))
        } finally {
            client.close()
        }
    }

    private fun newClient(process: FakeBrokerProcess) = LinuxHelperSessionBrokerClient(
        launchBroker = { process },
        expectedUid = { 1000L },
        startupTimeoutMillis = 2_000,
        defaultRequestTimeoutMillis = 2_000,
    )

    private fun uuid(): String = UUID.randomUUID().toString()
}

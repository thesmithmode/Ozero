package ru.ozero.desktop.vpn.linux

import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperSessionBrokerIdentityTest {
    @Test
    fun `broker expects the process real uid rather than effective uid or home ownership`(@TempDir tempDir: Path) {
        val status = tempDir.resolve("status")
        status.toFile().writeText("Name:\tjava\nUid:\t4294967294\t0\t0\t0\n")

        val uid = currentLinuxUid(status)

        assertEquals(4_294_967_294L, uid)
    }

    @Test
    fun `authorization metadata mismatch terminates untrusted helper before any lease request`() {
        assertRejectedStartup(
            process = FakeBrokerProcess(
                authorizationEventOverride =
                JSONObject().put("event", "authorized").put("version", 1).put("uid", 1001),
            ),
            expectedFailure = "identity did not match",
        )
    }

    @Test
    fun `authorization protocol metadata must have exact fields and version`() {
        assertRejectedStartup(
            process = FakeBrokerProcess(
                authorizationEventOverride = JSONObject()
                    .put("event", "authorized")
                    .put("version", 2)
                    .put("uid", 1000),
            ),
            expectedFailure = "invalid authorization metadata",
        )
        assertRejectedStartup(
            process = FakeBrokerProcess(
                authorizationEventOverride = JSONObject()
                    .put("event", "authorized")
                    .put("version", 1)
                    .put("uid", 1000)
                    .put("extra", "unexpected"),
            ),
            expectedFailure = "invalid authorization metadata",
        )
    }

    @Test
    fun `authorization and readiness identity metadata rejects malformed types as a matrix`() {
        val malformedAuthorization = listOf(
            JSONObject().put("event", "authorized").put("version", "1").put("uid", 1000) to
                "invalid authorization metadata",
            JSONObject().put("event", "authorized").put("version", 1.5).put("uid", 1000) to
                "invalid authorization metadata",
            JSONObject().put("event", "authorized").put("version", 1).put("uid", 1000.5) to
                "invalid authorization metadata",
            // A valid READY event arriving before authorization fails the readiness-order guard.
            JSONObject().put("event", "ready").put("version", 1).put("uid", 1000) to
                "invalid readiness metadata",
            JSONObject().put("event", "authorized").put("version", 1) to
                "invalid authorization metadata",
        )
        malformedAuthorization.forEach { (event, expectedFailure) ->
            assertRejectedStartup(
                process = FakeBrokerProcess(authorizationEventOverride = event),
                expectedFailure = expectedFailure,
            )
        }

        val malformedReadiness = listOf(
            JSONObject().put("event", "ready").put("version", "1").put("uid", 1000) to
                "invalid readiness metadata",
            JSONObject().put("event", "ready").put("version", 1.5).put("uid", 1000) to
                "invalid readiness metadata",
            JSONObject().put("event", "ready").put("version", 1).put("uid", "1000") to
                "invalid readiness metadata",
            JSONObject().put("event", "authorized").put("version", 1).put("uid", 1000) to
                "invalid authorization metadata",
            JSONObject().put("event", "ready").put("version", 1).put("uid", 1000).put("extra", true) to
                "invalid readiness metadata",
        )
        malformedReadiness.forEach { (event, expectedFailure) ->
            assertRejectedStartup(
                process = FakeBrokerProcess(readyEventOverride = event),
                expectedFailure = expectedFailure,
            )
        }
    }

    @Test
    fun `caller identity lookup failure rejects authorization and discards helper`() {
        val process = FakeBrokerProcess()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { throw IllegalStateException("uid lookup failed") },
            authorizationTimeoutMillis = 2_000,
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
            shutdownTimeoutMillis = 100,
        )
        try {
            val failure = org.junit.jupiter.api.Assertions.assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
            }
            assertTrue(failure.message.orEmpty().contains("Could not verify the Linux helper caller identity"))
            assertTrue(failure.helperDidNotRun)
            assertEquals(0, process.requestCount.get())
            assertEquals(1, process.destroyCalls.get())
        } finally {
            client.close()
        }
    }

    @Test
    fun `identity events accept long uid values and verify both startup stages`() {
        val process = FakeBrokerProcess(
            authorizationEventOverride = JSONObject().put("event", "authorized").put("version", 1).put("uid", 1000L),
            readyEventOverride = JSONObject().put("event", "ready").put("version", 1).put("uid", 1000L),
        )
        val lookups = AtomicInteger()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = {
                lookups.incrementAndGet()
                1000L
            },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
            shutdownTimeoutMillis = 100,
        )

        try {
            val lease = client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
            assertEquals(2, lookups.get())
            lease.stop()
        } finally {
            client.close()
        }
    }

    @Test
    fun `identity lookup failure during readiness rejects the unstarted lease`() {
        val lookups = AtomicInteger()
        val process = FakeBrokerProcess()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = {
                if (lookups.incrementAndGet() == 1) 1000L else error("readiness UID lookup failed")
            },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
            shutdownTimeoutMillis = 100,
        )

        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
            }
            assertTrue(failure.message.orEmpty().contains("Could not verify the Linux helper caller identity"))
            assertTrue(failure.helperDidNotRun)
            assertEquals(0, process.requestCount.get())
            assertEquals(1, process.destroyCalls.get())
        } finally {
            client.close()
        }
    }

    @Test
    fun `ready event identity mismatch terminates helper before lease request`() {
        assertRejectedStartup(
            process = FakeBrokerProcess(
                readyEventOverride = JSONObject().put("event", "ready").put("version", 1).put("uid", 1001),
            ),
            expectedFailure = "identity did not match",
        )
    }

    private fun assertRejectedStartup(
        process: FakeBrokerProcess,
        expectedFailure: String,
        expectedUid: () -> Long = { 1000L },
    ) {
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = expectedUid,
            authorizationTimeoutMillis = 2_000,
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
            shutdownTimeoutMillis = 100,
        )

        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
            }

            assertTrue(failure.helperDidNotRun)
            assertTrue(failure.message.orEmpty().contains(expectedFailure))
            assertEquals(1, process.destroyCalls.get())
            assertEquals(0, process.requestCount.get())
            assertEquals(0, process.exitValue())
        } finally {
            client.close()
        }
    }
}

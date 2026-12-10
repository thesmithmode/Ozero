package ru.ozero.desktop.vpn.linux

import java.nio.file.Path
import java.util.UUID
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
    fun `ready event identity mismatch terminates helper before lease request`() {
        assertRejectedStartup(
            process = FakeBrokerProcess(
                readyEventOverride = JSONObject().put("event", "ready").put("version", 1).put("uid", 1001),
            ),
            expectedFailure = "identity did not match",
        )
    }

    private fun assertRejectedStartup(process: FakeBrokerProcess, expectedFailure: String) {
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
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

package ru.ozero.desktop.vpn.linux

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperBrokerDiagnosticTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `structured route conflict response is mapped to a safe Russian message`() {
        val process = FakeBrokerProcess(
            startError = "A conflicting VPN route policy is active; disconnect the other VPN and retry. " +
                "Ozero left existing routes unchanged.",
            startErrorCode = "ROUTE_CONFLICT",
            startErrorParams = JSONObject()
                .put("interface", "karing0")
                .put("owner", "karing")
                .put("handoverManager", "network-manager"),
        )
        val client = newClient(process)

        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(uuid(), JSONObject().put("mode", "routes"))
            }

            assertTrue(failure.message.orEmpty().contains("Обнаружен конфликт маршрутизации"))
            assertFalse(failure.message.orEmpty().contains("A conflicting VPN route policy is active"))
            assertEquals(
                LinuxHelperFailureDetails("ROUTE_CONFLICT", "karing0", "karing", "network-manager"),
                linuxHelperFailureDetails(failure),
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun `structured error responses reject fields outside each mode allowlist`() {
        val invalidErrors = listOf(
            "ROUTE_CONFLICT" to JSONObject().put("interface", "lo\nsecret=value"),
            "PORT_IN_USE" to JSONObject().put("engine", "opera"),
            "DEPENDENCY_MISSING" to JSONObject().put("dependency", "untrusted-package"),
            "TOOL_UNSUPPORTED" to JSONObject().put("tool", "unexpected-tool"),
        )

        invalidErrors.forEach { (code, params) ->
            val process = FakeBrokerProcess(
                startError = "Unsafe structured error details",
                startErrorCode = code,
                startErrorParams = params,
            )
            val client = newClient(process)

            try {
                val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                    client.start(uuid(), JSONObject().put("mode", "routes"))
                }

                assertTrue(failure.message.orEmpty().contains("unsupported error code"))
                assertFalse(failure.message.orEmpty().contains("untrusted-package"))
                assertEquals(1, process.requestCount.get())
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `failed start cleanup makes a later stop a no-op`() {
        val process = FakeBrokerProcess(ignoreStarts = true)
        val client = newClient(process)
        val leaseId = uuid()

        try {
            assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(leaseId, JSONObject().put("mode", "hev"), timeoutMillis = 50)
            }

            client.stop(leaseId)

            assertEquals(2, process.requestCount.get())
        } finally {
            client.close()
        }
    }

    @Test
    fun `asynchronous exit event completes the matching lease signal`() {
        val process = FakeBrokerProcess()
        val client = newClient(process)
        try {
            val lease = client.start(uuid(), JSONObject().put("mode", "hev"))
            process.send(
                JSONObject()
                    .put("event", "exit")
                    .put("leaseId", lease.leaseId)
                    .put("exitCode", 23),
            )

            assertEquals(23, lease.exitSignal.get(2, TimeUnit.SECONDS))
        } finally {
            client.close()
        }
    }

    @Test
    fun `broker EOF completes active lease signals exceptionally`() {
        val process = FakeBrokerProcess()
        val client = newClient(process)
        try {
            val lease = client.start(uuid(), JSONObject().put("mode", "hev"))
            process.closeStdout()

            assertThrows(ExecutionException::class.java) {
                lease.exitSignal.get(2, TimeUnit.SECONDS)
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `broker launch failure records sanitized cause and stack details`() {
        val store = DesktopLogStore(tempDir.resolve("desktop.log"))
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { throw IOException("launch failed token=secret-value-should-not-be-logged") },
            expectedUid = { 1000L },
            diagnosticLogger = { message, failure ->
                DesktopConnectionDiagnostics.recordFailure(store, "Linux helper broker", message, failure)
            },
        )

        val failure = assertThrows(LinuxHelperBrokerException::class.java) {
            client.start(uuid(), JSONObject().put("mode", "hev"), 2_000)
        }
        assertTrue(failure.helperDidNotRun)

        val log = store.readRecent().joinToString("\n")
        assertTrue(log.contains("caused by: java.io.IOException: launch failed"))
        assertTrue(log.contains("LinuxHelperSessionBrokerClient.ensureReady"))
        assertFalse(log.contains("secret-value-should-not-be-logged"))
    }

    @Test
    fun `shutdown cleanup failure is recorded through the diagnostic logger once`() {
        val store = DesktopLogStore(tempDir.resolve("shutdown.log"))
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { throw IOException("not launched") },
            diagnosticLogger = { message, failure ->
                DesktopConnectionDiagnostics.recordFailure(store, "Linux helper broker", message, failure)
            },
        )
        val failure = IOException("helper cleanup failed")

        client.recordShutdownFailure(failure)
        client.recordShutdownFailure(failure)

        val entries = store.readRecent()
        assertEquals(1, entries.count { it.contains("Linux helper lease cleanup failed during shutdown") })
        assertTrue(entries.any { it.contains("java.io.IOException: helper cleanup failed") })
    }

    @Test
    fun `remote diagnostics retain sanitized message and bounded remote stack`() {
        val store = DesktopLogStore(tempDir.resolve("remote-diagnostic.log"))
        val frame = JSONObject()
            .put("event", "diagnostic")
            .put("version", 1)
            .put("operation", "start")
            .put("requestId", "12345678-1234-1234-1234-123456789abc")
            .put("mode", "singbox-tun")
            .put("type", "ValueError")
            .put("message", "bad credentials token=remote-secret-value-should-not-leak")
            .put(
                "stack",
                JSONArray().put(
                    JSONObject()
                        .put("file", "/private/path/session_helper.py")
                        .put("line", 42)
                        .put("function", "start_lease"),
                ),
            )

        val remoteFailure = requireNotNull(parseLinuxHelperDiagnosticFrame(frame.toString()))
        DesktopConnectionDiagnostics.recordFailure(store, "Linux helper broker", "Remote helper failure", remoteFailure)
        val log = store.readRecent().joinToString("\n")

        assertTrue(
            log.contains(
                "Remote helper start mode=singbox-tun requestId=12345678-1234-1234-1234-123456789abc " +
                    "failed: ValueError: bad credentials token=<redacted>",
            ),
        )
        assertTrue(log.contains("ozero.helper.start_lease(session_helper.py:42)"))
        assertFalse(log.contains("remote-secret-value-should-not-leak"))
        assertFalse(log.contains("/private/path"))
    }

    @Test
    fun `remote request diagnostic retains ID when unsupported mode is omitted and sanitizes log`() {
        val store = DesktopLogStore(tempDir.resolve("remote-request-diagnostic.log"))
        val requestId = "12345678-1234-1234-1234-123456789abc"
        val secret = "request-diagnostic-secret-should-not-leak"
        val frame = JSONObject()
            .put("event", "diagnostic")
            .put("version", 1)
            .put("operation", "request")
            .put("requestId", requestId)
            .put("mode", JSONObject.NULL)
            .put("type", "HelperError")
            .put("message", "Request mode is unsupported token=$secret")
            .put(
                "stack",
                JSONArray().put(
                    JSONObject()
                        .put("file", "ozero-net-helper")
                        .put("line", 4718)
                        .put("function", "validate_session_start_payload"),
                ),
            )

        val remoteFailure = requireNotNull(parseLinuxHelperDiagnosticFrame(frame.toString()))
        DesktopConnectionDiagnostics.recordFailure(store, "Linux helper broker", "Remote helper failure", remoteFailure)
        val log = store.readRecent().joinToString("\n")

        assertTrue(
            log.contains(
                "Remote helper request requestId=$requestId failed: " +
                    "HelperError: Request mode is unsupported token=<redacted>",
            ),
        )
        assertTrue(log.contains("ozero.helper.validate_session_start_payload(ozero-net-helper:4718)"))
        assertFalse(log.contains(secret))
    }

    @Test
    fun `remote diagnostic parser rejects malformed and oversized frames`() {
        assertEquals(null, parseLinuxHelperDiagnosticFrame("{not-json"))
        assertEquals(null, parseLinuxHelperDiagnosticFrame("{" + "x".repeat(8_200) + "}"))
        val excessiveStack = JSONArray()
        repeat(13) {
            excessiveStack.put(
                JSONObject()
                    .put("file", "ozero-net-helper")
                    .put("line", 1)
                    .put("function", "validate_session_start_payload"),
            )
        }
        assertEquals(
            null,
            parseLinuxHelperDiagnosticFrame(
                JSONObject()
                    .put("event", "diagnostic")
                    .put("version", 1)
                    .put("operation", "request")
                    .put("requestId", "12345678-1234-1234-1234-123456789abc")
                    .put("mode", JSONObject.NULL)
                    .put("type", "HelperError")
                    .put("message", "Request mode is unsupported")
                    .put("stack", excessiveStack)
                    .toString(),
            ),
        )
        assertEquals(
            null,
            parseLinuxHelperDiagnosticFrame(
                JSONObject()
                    .put("event", "diagnostic")
                    .put("version", 1)
                    .put("operation", "request")
                    .put("requestId", "invalid")
                    .put("mode", "invalid")
                    .put("type", "ValueError")
                    .put("message", "bad")
                    .put("stack", JSONArray())
                    .put("payload", "must be rejected")
                    .toString(),
            ),
        )
    }

    @Test
    fun `diagnostic stream read failures retain sanitized cause and stack`() {
        val store = DesktopLogStore(tempDir.resolve("diagnostic-stream-failure.log"))
        val streamFailure = IOException("stderr pipe failed password=diagnostic-secret")

        drainLinuxHelperDiagnostics(
            input = object : InputStream() {
                override fun read(): Int = throw streamFailure
            },
            recordFailure = { message, failure ->
                DesktopConnectionDiagnostics.recordFailure(store, "Linux helper broker", message, failure)
            },
        )

        val log = store.readRecent().joinToString("\n")
        assertTrue(log.contains("Linux helper diagnostic stream failed"))
        assertTrue(log.contains("caused by: java.io.IOException: stderr pipe failed password=<redacted>"))
        assertTrue(log.contains("LinuxHelperBrokerDiagnosticTest"))
        assertFalse(log.contains("diagnostic-secret"))
    }

    @Test
    fun `engine log frames reach the log store with bounded sanitized severity`() {
        val store = DesktopLogStore(tempDir.resolve("engine-log.log"))
        val frame = JSONObject()
            .put("event", "engine_log")
            .put("version", 1)
            .put("level", "WARN")
            .put("component", "sing-box")
            .put("message", "outbound failed token=engine-secret")
            .toString()
        val events = mutableListOf<String>()

        drainLinuxHelperDiagnostics(
            ByteArrayInputStream(frame.toByteArray() + byteArrayOf('\n'.code.toByte())),
            { _, _ -> throw AssertionError("An engine log must not be handled as a broker failure") },
        ) { level, component, message ->
            events += "$level [$component] $message"
            store.append(level, component, message)
        }

        assertEquals(listOf("WARN [sing-box] outbound failed token=<redacted>"), events)
        val savedLog = store.readRecent().single()
        assertTrue(savedLog.contains(" WARN [sing-box] outbound failed token=<redacted>"))
        assertFalse(savedLog.contains("engine-secret"))
    }
}

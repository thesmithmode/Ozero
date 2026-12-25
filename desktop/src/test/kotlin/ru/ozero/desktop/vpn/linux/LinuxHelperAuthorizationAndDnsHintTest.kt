package ru.ozero.desktop.vpn.linux

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

@Timeout(15)
class LinuxHelperAuthorizationAndDnsHintTest {
    private val payload = JSONObject().put("mode", "warp")

    private fun client(process: Process) = LinuxHelperSessionBrokerClient(
        launchBroker = { process },
        expectedUid = { 1000L },
        authorizationTimeoutMillis = 2_000,
        startupTimeoutMillis = 2_000,
        defaultRequestTimeoutMillis = 2_000,
        shutdownTimeoutMillis = 2_000,
    )

    private class AuthorizationExit(private val status: Int, private val eofFirst: Boolean) : Process() {
        val commands = ByteArrayOutputStream()
        override fun getOutputStream() = commands
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream("sensitive diagnostic".toByteArray())
        override fun waitFor() = status
        override fun waitFor(timeout: Long, unit: TimeUnit) = true
        override fun exitValue() = status
        override fun destroy() = Unit
        override fun onExit(): CompletableFuture<Process> =
            if (eofFirst) CompletableFuture() else CompletableFuture.completedFuture(this)
    }

    @Test
    fun `agent follows XWayland only when the JVM uses it and no GTK backend is selected`() {
        val mixed = mapOf("DISPLAY" to ":3", "WAYLAND_DISPLAY" to "wayland-0")
        val xwayland = mixed.toMutableMap()
        configureAuthAgentDisplay(xwayland) { true }
        assertEquals(mixed + ("GDK_BACKEND" to "x11,wayland"), xwayland)
        val wayland = mixed.toMutableMap()
        configureAuthAgentDisplay(wayland) { false }
        assertEquals(mixed, wayland)
        for (original in listOf(mixed - "DISPLAY", mixed - "WAYLAND_DISPLAY", mixed + ("GDK_BACKEND" to "wayland"))) {
            val actual = original.toMutableMap()
            configureAuthAgentDisplay(actual) { error("No display probe expected") }
            assertEquals(original, actual)
        }
    }

    @Test
    fun `cancel and failed authentication give distinct guidance without retrying privileged commands`() {
        for (status in listOf(126, 127)) {
            for (eofFirst in listOf(true, false)) {
                val process = AuthorizationExit(status, eofFirst)
                client(process).use { broker ->
                    val id = UUID.randomUUID().toString()
                    val failure = assertThrows(LinuxHelperBrokerException::class.java) { broker.start(id, payload) }
                    assertTrue(failure.helperDidNotRun)
                    val hint = requireNotNull(linuxHelperInstallHint(IOException("outer", failure)))
                    assertEquals(failure.message, hint)
                    assertTrue("Polkit" in hint)
                    assertTrue("повторите" in hint)
                    assertEquals(status == 126, "отмен" in hint)
                    assertEquals(status == 127, "pkexec" in hint)
                    assertFalse("sensitive" in hint)
                    broker.stop(id)
                    assertEquals(0, process.commands.size())
                }
            }
        }
    }

    @Test
    fun `actual agent failures identify envelope prompt and authentication without replaying commands`() {
        val cases = mapOf(
            84 to "AUTH_AGENT_REQUEST_REJECTED",
            85 to "AUTH_AGENT_NO_PROMPT",
            86 to "AUTH_AGENT_AUTHENTICATION_FAILED",
        )
        for ((status, code) in cases) {
            for (eofFirst in listOf(true, false)) {
                val process = AuthorizationExit(status, eofFirst)
                client(process).use { broker ->
                    val id = UUID.randomUUID().toString()
                    val failure = assertThrows(LinuxHelperBrokerException::class.java) { broker.start(id, payload) }
                    assertTrue(failure.helperDidNotRun)
                    assertEquals(code, failure.errorCode)
                    assertEquals(linuxHelperFailureText(code, JSONObject()), linuxHelperInstallHint(failure))
                    assertFalse(failure.message.orEmpty().contains("sensitive"))
                    broker.stop(id)
                    assertEquals(0, process.commands.size())
                }
            }
        }
    }

    @Test
    fun `status after readiness is a helper exit and must not be attributed to Polkit`() {
        for (code in listOf(84, 85, 86, 126, 127)) {
            val process = FakeBrokerProcess(shutdownExitCode = code)
            val broker = client(process)
            try {
                val lease = broker.start(UUID.randomUUID().toString(), payload)
                process.signalExitBeforeStdoutEof()
                val failure = assertThrows(ExecutionException::class.java) {
                    lease.exitSignal.get(2, TimeUnit.SECONDS)
                }
                assertNull(linuxHelperInstallHint(failure))
                assertFalse((failure.cause as LinuxHelperBrokerException).helperDidNotRun)
            } finally {
                process.destroy()
                runCatching { broker.close() }
            }
        }
    }

    @Test
    fun `installed agent failures give safe guidance without launching again`() {
        val reasons = mapOf(80 to "графический", 81 to "зарегистрировать", 82 to "безопасно", 83 to "pkexec")
        for ((status, reason) in reasons) {
            for (eofFirst in listOf(true, false)) {
                val process = AuthorizationExit(status, eofFirst)
                client(process).use { broker ->
                    val id = UUID.randomUUID().toString()
                    val failure = assertThrows(LinuxHelperBrokerException::class.java) { broker.start(id, payload) }
                    assertTrue(failure.helperDidNotRun)
                    val hint = requireNotNull(linuxHelperInstallHint(failure))
                    assertTrue(reason in hint)
                    assertFalse("sensitive" in hint)
                    broker.stop(id)
                    assertEquals(0, process.commands.size())
                }
            }
        }
    }

    @Test
    fun `wrapped DNS failures carry safe service advice and do not require a new broker`() {
        for (code in listOf("RESOLVER_UNAVAILABLE", "RESOLVER_ACCESS_DENIED")) {
            var rejected = false
            val process = FakeBrokerProcess(responseOverride = { request ->
                val response = JSONObject().put("requestId", request.getString("requestId"))
                if (!rejected) {
                    rejected = true
                    response.put("ok", false).put("error", "sensitive diagnostic")
                        .put("error_code", code).put("error_params", JSONObject())
                } else {
                    response.put("ok", true).put("result", JSONObject().put("ready", "READY"))
                }
            })
            client(process).use { broker ->
                val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                    broker.start(UUID.randomUUID().toString(), payload)
                }
                val hint = requireNotNull(linuxHelperInstallHint(IOException("outer", failure)))
                assertEquals(failure.message, hint)
                assertTrue("systemd-resolved" in hint)
                assertEquals(code == "RESOLVER_ACCESS_DENIED", "D-Bus" in hint)
                assertFalse("sensitive" in hint)
                broker.start(UUID.randomUUID().toString(), payload).close()
                assertEquals(4, process.requestCount.get())
            }
        }
    }

    @Test
    fun `a response cannot claim a local Polkit authorization failure`() {
        for (code in linuxLocalAuthorizationErrorCodes) {
            val process = FakeBrokerProcess(startError = "refused", startErrorCode = code)
            client(process).use { broker ->
                val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                    broker.start(UUID.randomUUID().toString(), payload)
                }
                assertTrue(failure.message.orEmpty().contains("unsupported error code"))
                assertFalse(failure.helperDidNotRun)
                assertNull(linuxHelperInstallHint(failure))
                assertEquals(1, process.requestCount.get())
            }
        }
    }

    @Test
    fun `free form failure text never creates a trusted local authorization hint`() {
        assertNull(linuxHelperInstallHint(IOException("pkexec status 126")))
        assertNull(linuxHelperInstallHint(LinuxHelperBrokerException("pkexec status 127", helperDidNotRun = true)))
        assertNull(
            linuxHelperInstallHint(LinuxHelperBrokerException("systemd-resolved failed", errorCode = "HELPER_FAILED")),
        )
    }

    @Test
    fun `structured hints survive unknown wrappers and preserve cause priority`() {
        val codes = listOf(
            "POLKIT_CANCELLED",
            "POLKIT_FAILED",
            "AUTH_AGENT_DISPLAY_UNAVAILABLE",
            "AUTH_AGENT_REGISTRATION_FAILED",
            "AUTH_AGENT_SECURITY_FAILED",
            "AUTH_AGENT_LAUNCH_FAILED",
            "AUTH_AGENT_REQUEST_REJECTED",
            "AUTH_AGENT_NO_PROMPT",
            "AUTH_AGENT_AUTHENTICATION_FAILED",
            "RESOLVER_UNAVAILABLE",
            "RESOLVER_ACCESS_DENIED",
        )
        for (code in codes) {
            val inner = LinuxHelperBrokerException("private details", errorCode = code)
            val unknown = LinuxHelperBrokerException("unknown", cause = inner, errorCode = "HELPER_FAILED")
            val failure = IOException("outer", LinuxHelperBrokerException("no code", cause = unknown))
            assertEquals(linuxHelperFailureText(code, JSONObject()), linuxHelperInstallHint(failure))
        }

        val dependency = LinuxHelperDependency.NETWORK_MANAGER
        val both = LinuxHelperBrokerException("both", missingDependency = dependency, errorCode = "POLKIT_FAILED")
        assertEquals(dependency.installHint, linuxHelperInstallHint(both))
        val outer = LinuxHelperBrokerException("outer", cause = both, errorCode = "POLKIT_CANCELLED")
        assertEquals(linuxHelperFailureText("POLKIT_CANCELLED", JSONObject()), linuxHelperInstallHint(outer))
    }

    @Test
    fun `unknown cyclic causes do not produce a hint`() {
        val first = IOException("first")
        val second = LinuxHelperBrokerException("second", cause = first, errorCode = "HELPER_FAILED")
        first.initCause(second)
        assertNull(linuxHelperInstallHint(first))
    }
}

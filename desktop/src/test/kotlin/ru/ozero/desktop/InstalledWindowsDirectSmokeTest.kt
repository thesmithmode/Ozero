package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxPolicyTunRunner
import ru.ozero.desktop.vpn.routing.RouteConfigurationException

class InstalledWindowsDirectSmokeTest {
    @Test
    fun `classifier startup diagnostics distinguish fixed failures without exposing runtime text`() {
        val cases = mapOf(
            "sing-box validation timed out." to "config-timeout",
            "sing-box executable is not installed or bundled." to "executable-unavailable",
            "sing-box executable is not executable." to "executable-not-executable",
            "sing-box configuration is empty." to "config-empty",
            "Sing-box validation failed (InterruptedException)." to "validation-interrupted",
            "Sing-box startup failed (InterruptedException)." to "process-interrupted",
            "sing-box config rejected (exit 1)." to "config-rejected",
            "sing-box did not start." to "process-not-started",
            "sing-box did not become ready before startup timed out." to "process-timeout",
            "sing-box exited during startup (exit -1)." to "process-exit",
            "Could not validate config (IOException)." to "validation-io",
            "Could not launch config validation (IOException)." to "validation-launch-io",
            "Could not launch config validation (IOException; win32=5)." to "validation-launch-access-denied",
            "Could not launch config validation (IOException; win32=2)." to "validation-launch-file-missing",
            "Could not launch config validation (IOException; win32=3)." to "validation-launch-path-missing",
            "Could not launch config validation (IOException; win32=193)." to "validation-launch-invalid-executable",
            "Could not launch config validation (IOException; win32=740)." to "validation-launch-elevation-required",
            "Could not launch config validation (IOException; win32=1234)." to "validation-launch-win32-other",
            "Could not launch config validation (IOException; createpipe=5)." to "validation-launch-pipe-access-denied",
            "Could not launch config validation (IOException; createpipe=6)." to
                "validation-launch-pipe-invalid-handle",
            "Could not launch config validation (IOException; createpipe=8)." to "validation-launch-pipe-memory",
            "Could not launch config validation (IOException; createpipe=87)." to
                "validation-launch-pipe-invalid-parameter",
            "Could not launch config validation (IOException; createpipe=1450)." to "validation-launch-pipe-resources",
            "Could not launch config validation (IOException; createpipe=1234)." to "validation-launch-pipe-other",
            "Could not launch config validation (AccessDeniedException)." to "validation-launch-other-io",
            "Could not validate config (output; IOException)." to "validation-output-io",
            "Could not validate config (stdin-open; IOException)." to "validation-stdin-open-io",
            "Could not validate config (stdin-write; IOException)." to "validation-stdin-write-io",
            "Could not validate config (stdin-close; IOException)." to "validation-stdin-close-io",
            "Could not validate config (wait; IOException)." to "validation-wait-io",
            "Could not validate config (SecurityException)." to "validation-security",
            "Could not validate config (IllegalStateException)." to "validation-state",
            "Could not validate config (IllegalArgumentException)." to "validation-argument",
            "Could not validate config (UnsupportedOperationException)." to "validation-unsupported",
            "Could not validate config (NullPointerException)." to "validation-null",
            "Could not validate config (UncheckedIOException)." to "validation-unchecked-io",
            "Could not validate config (AccessDeniedException)." to "validation-path-denied",
            "Could not validate config (NoSuchFileException)." to "validation-file-absent",
            "Could not validate config (FileSystemException)." to "validation-filesystem",
            "Could not validate config (IllegalThreadStateException)." to "validation-thread-state",
            "Could not validate config (CancellationException)." to "validation-cancelled",
            "Could not validate config (RejectedExecutionException)." to "validation-executor",
            "Could not create config (IOException)." to "config-create-error",
            "Could not validate config (IOException; win32=5)." to "validation-access-denied",
            "Could not validate config (IOException; win32=2)." to "validation-file-missing",
            "Could not validate config (IOException; win32=3)." to "validation-path-missing",
            "Could not validate config (IOException; win32=193)." to "validation-invalid-executable",
            "Could not validate config (IOException; win32=740)." to "validation-elevation-required",
            "Could not validate config (IOException; win32=1234)." to "validation-win32-other",
            "Could not start sing-box (IOException)." to "process-start-error",
            "Could not start sing-box (IOException; win32=5)." to "process-start-error",
            "An engine target exited before sing-box started." to "target-before-start",
            "An engine target exited before sing-box became active." to "target-before-active",
        )
        cases.forEach { (message, category) ->
            assertEquals(
                category,
                InstalledWindowsDirectSmoke.failureCategory(SingboxPolicyTunRunner.State.Failed(message)),
            )
        }
        assertEquals(
            "startup",
            InstalledWindowsDirectSmoke.failureCategory(
                SingboxPolicyTunRunner.State.Failed("sing-box config rejected (exit secret)."),
            ),
        )
    }

    @Test
    fun `startup diagnostics never include paths endpoints or exception text`() {
        fun category(failure: Exception) = InstalledWindowsDirectSmoke.failureCategory(
            SingboxPolicyTunRunner.State.Failed("private profile", failure),
        )
        assertEquals("classifier-prepare", category(IllegalStateException("Classifier service preparation failed")))
        assertEquals("classifier-rpc", category(IllegalStateException("Classifier service request failed")))
        assertEquals("broker-busy", category(IllegalStateException("Windows broker is already in use")))
        val service = IllegalStateException(
            "Classifier service preparation failed",
            java.io.IOException("private path"),
        )
        assertEquals("classifier-prepare", category(RouteConfigurationException("private wrapper", service)))
        assertEquals("classifier-start", category(RouteConfigurationException("Windows classifier preparation failed")))
        assertEquals("hev-start", category(RouteConfigurationException("Windows network service could not start HEV")))
        val first = IllegalStateException("private endpoint")
        val cycle = IllegalStateException("private command", first)
        first.initCause(cycle)
        assertEquals("routes", category(RouteConfigurationException("private wrapper", cycle)))
        assertEquals("configuration", category(IllegalArgumentException("private config")))
        assertEquals("io", category(java.io.IOException("endpoint")))
        assertEquals("startup", category(IllegalStateException("private profile")))
        assertEquals("startup", InstalledWindowsDirectSmoke.failureCategory(null))
    }

    @Test
    fun `DNS probe requires matching question a complete nontruncated response and an answer`() {
        val query = byteArrayOf(0x4f, 0x5a, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 1, 97, 0, 0, 1, 0, 1)
        val response = query.copyOf(query.size + 16).apply {
            this[2] = 0x81.toByte()
            this[3] = 0x80.toByte()
            this[7] = 1
        }
        assertTrue(InstalledWindowsDirectSmoke.validDnsResponse(query, response, response.size))
        for (index in listOf(0, 2, 3, 5, 7, 13)) {
            val invalid = response.copyOf()
            invalid[index] = when (index) {
                2 -> 0x83.toByte()
                3 -> 0x83.toByte()
                else -> (invalid[index].toInt() xor 1).toByte()
            }
            assertFalse(InstalledWindowsDirectSmoke.validDnsResponse(query, invalid, invalid.size))
        }
        assertFalse(InstalledWindowsDirectSmoke.validDnsResponse(query, response, query.size))
    }
}

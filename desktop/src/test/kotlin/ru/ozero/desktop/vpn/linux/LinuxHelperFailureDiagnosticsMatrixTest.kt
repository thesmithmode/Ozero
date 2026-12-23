package ru.ozero.desktop.vpn.linux

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class LinuxHelperFailureDiagnosticsMatrixTest {
    @Test
    fun `authorization and resolver hints survive wrapped failures`() {
        val codes = listOf(
            "POLKIT_CANCELLED",
            "POLKIT_FAILED",
            "AUTH_AGENT_DISPLAY_UNAVAILABLE",
            "AUTH_AGENT_REGISTRATION_FAILED",
            "AUTH_AGENT_SECURITY_FAILED",
            "AUTH_AGENT_LAUNCH_FAILED",
            "RESOLVER_UNAVAILABLE",
            "RESOLVER_ACCESS_DENIED",
        )
        for (code in codes) {
            val failure = LinuxHelperBrokerException("failure", errorCode = code)
            assertEquals(
                linuxHelperFailureText(code, JSONObject()),
                linuxHelperInstallHint(IllegalStateException("wrapper", failure)),
                code,
            )
        }
    }

    @Test
    fun `dependency hint takes precedence over error code`() {
        for (dependency in LinuxHelperDependency.entries) {
            val failure = LinuxHelperBrokerException(
                "missing",
                missingDependency = dependency,
                errorCode = "POLKIT_CANCELLED",
            )
            assertEquals(dependency.installHint, linuxHelperInstallHint(failure))
        }
    }

    @Test
    fun `unknown helper codes do not hide a recognized nested failure`() {
        val resolver = LinuxHelperBrokerException("resolver", errorCode = "RESOLVER_ACCESS_DENIED")
        val cancelled = LinuxHelperBrokerException("cancelled", errorCode = "POLKIT_CANCELLED")
        val unknown = LinuxHelperBrokerException("unknown", resolver, errorCode = "FUTURE_CODE")
        val outer = LinuxHelperBrokerException("outer", cancelled, errorCode = "RESOLVER_UNAVAILABLE")

        assertEquals(linuxHelperFailureText("RESOLVER_ACCESS_DENIED", JSONObject()), linuxHelperInstallHint(unknown))
        assertEquals(
            linuxHelperFailureText("POLKIT_CANCELLED", JSONObject()),
            linuxHelperInstallHint(IllegalStateException(cancelled)),
        )
        assertEquals(linuxHelperFailureText("RESOLVER_UNAVAILABLE", JSONObject()), linuxHelperInstallHint(outer))
    }

    @Test
    fun `unclassified and cyclic failures terminate without a hint`() {
        val first = IllegalStateException("first")
        val second = IllegalStateException("second")
        first.initCause(second)
        second.initCause(first)
        assertNull(linuxHelperInstallHint(first))
        assertNull(linuxHelperFailureDetails(first))
        assertNull(linuxHelperFailureDetails(null))
        assertNull(linuxHelperInstallHint(LinuxHelperBrokerException("unknown", errorCode = "UNKNOWN")))
    }

    @Test
    fun `structured details retain ownership and manager through wrappers`() {
        val failure = LinuxHelperBrokerException(
            "conflict",
            errorCode = "ROUTE_CONFLICT",
            conflictInterface = "tun0",
            conflictOwner = "karing",
            handoverManager = "NetworkManager",
        )
        assertEquals(
            LinuxHelperFailureDetails("ROUTE_CONFLICT", "tun0", "karing", "NetworkManager"),
            linuxHelperFailureDetails(IllegalStateException("wrapper", failure)),
        )
    }

    @Test
    fun `relay tokens reject malformed encodings and erase input`() {
        val inputs = listOf("", "A".repeat(42), "!".repeat(43), "A".repeat(42) + "B")
        for (input in inputs) {
            val encoded = input.toByteArray(Charsets.US_ASCII)
            assertNull(LinuxHelperRelayToken.decodeAndClear(encoded))
            assertEquals(true, encoded.all { it == 0.toByte() })
        }
    }
}

package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException

class InstalledLinuxFptnPolicySmokeTest {
    @Test
    fun `diagnostics expose only known failure categories`() {
        val categories = mapOf(
            "FPTN authentication failed" to "native_auth",
            "FPTN server could not be reached" to "native_resolve",
            "FPTN tunnel could not start" to "native_tun",
            "FPTN connection failed" to "native_generic",
            "FPTN host runner readiness timed out" to "native_timeout",
            "FPTN host runner exited before readiness" to "native_early_exit",
            "FPTN host runner closed its event stream" to "native_event_eof",
            "FPTN host runner returned an unexpected event" to "native_event_mismatch",
            "FPTN host runner exited during route activation" to "native_exit_before_publication",
        )
        for ((message, category) in categories) {
            assertEquals(category, InstalledLinuxFptnPolicySmoke.fptnSmokeFailureCategory(Exception(message)))
        }
        assertEquals("unclassified", InstalledLinuxFptnPolicySmoke.fptnSmokeFailureCategory(null))
        assertEquals(
            "unclassified", InstalledLinuxFptnPolicySmoke.fptnSmokeFailureCategory(Exception("private token")),
        )
        val helper = LinuxHelperBrokerException("private endpoint", errorCode = "ROUTE_CONFLICT")
        assertEquals(
            "helper_ROUTE_CONFLICT", InstalledLinuxFptnPolicySmoke.fptnSmokeFailureCategory(Exception("outer", helper)),
        )
        val invalid = LinuxHelperBrokerException("private endpoint", errorCode = "not-valid")
        assertEquals("unclassified", InstalledLinuxFptnPolicySmoke.fptnSmokeFailureCategory(invalid))
    }
}

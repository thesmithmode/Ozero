package ru.ozero.desktop.engines.urnetwork

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UrnetworkDesktopAvailabilityTest {
    @Test
    fun `valid bootstrap is not treated as a ready desktop runtime`() {
        val validation = UrnetworkDesktopSessionConfig.validate(VALID_CONFIG)

        assertTrue(validation is UrnetworkDesktopSessionConfig.Validation.Ready)
        val diagnostic = UrnetworkDesktopAvailability.diagnose(VALID_CONFIG, "Linux", "x86_64")

        assertFalse(diagnostic.available)
        assertEquals(UrnetworkDesktopAvailability.Code.HOST_RUNTIME_MISSING, diagnostic.code)
        assertTrue(diagnostic.message.contains("not integrated"))
        assertTrue(diagnostic.missingRuntimeFields.any { it.contains("tunnel adapter") })
    }

    @Test
    fun `valid bootstrap remains unavailable on both supported desktop targets`() {
        listOf("Linux", "Windows 11").forEach { osName ->
            val diagnostic = UrnetworkDesktopAvailability.diagnose(VALID_CONFIG, osName, "amd64")

            assertFalse(diagnostic.available, osName)
            assertEquals(UrnetworkDesktopAvailability.Code.HOST_RUNTIME_MISSING, diagnostic.code, osName)
        }
    }

    @Test
    fun `availability diagnostics redact credentials and bootstrap data`() {
        val diagnostic = UrnetworkDesktopAvailability.diagnose(VALID_CONFIG, "Windows 11", "x86_64")

        assertFalse(diagnostic.message.contains(CLIENT_JWT))
        assertFalse(diagnostic.message.contains(NETWORK_SPACE_JSON))
        assertFalse(diagnostic.toString().contains(CLIENT_JWT))
        assertFalse(diagnostic.toString().contains(NETWORK_SPACE_JSON))
    }

    @Test
    fun `missing credentials preserve runtime blocker in fail closed diagnostic`() {
        val diagnostic = UrnetworkDesktopAvailability.diagnose(null, "Linux", "x86_64")

        assertEquals(UrnetworkDesktopAvailability.Code.MISSING_AUTH_FIELDS, diagnostic.code)
        assertEquals(listOf("clientJwt"), diagnostic.missingAuthenticationFields)
        assertTrue(diagnostic.missingRuntimeFields.any { it.contains("tunnel adapter") })
        assertFalse(diagnostic.available)
    }

    @Test
    fun `unsupported platform remains unavailable even with a valid bootstrap`() {
        val diagnostic = UrnetworkDesktopAvailability.diagnose(VALID_CONFIG, "macOS", "aarch64")

        assertEquals(UrnetworkDesktopAvailability.Code.UNSUPPORTED_PLATFORM, diagnostic.code)
        assertEquals("macOS aarch64", diagnostic.target)
        assertFalse(diagnostic.available)
    }

    @Test
    fun `preferences capability cannot be used as runtime readiness`() {
        val capability = UrnetworkDesktopCapability.PREFERENCES_ONLY

        assertTrue(capability.preferencesModelAvailable)
        assertFalse(capability.profileImportAvailable)
        assertFalse(capability.runtimeAvailable)
        assertFalse(capability.canConnect)
    }

    @Test
    fun `invalid config parser diagnostics never echo supplied secret`() {
        val diagnostic = UrnetworkDesktopAvailability.diagnose("not-json-$CLIENT_JWT", "Linux", "x86_64")

        assertEquals(UrnetworkDesktopAvailability.Code.INVALID_CONFIG, diagnostic.code)
        assertFalse(diagnostic.message.contains(CLIENT_JWT))
    }

    private companion object {
        const val CLIENT_JWT = "sensitive-client-token"
        const val NETWORK_SPACE_JSON = "{\"key\":{\"host_name\":\"ur.network\"},\"values\":{}}"
        val VALID_CONFIG = JSONObject()
            .put("clientJwt", CLIENT_JWT)
            .put("networkSpaceJson", NETWORK_SPACE_JSON)
            .put("instanceId", "desktop-instance")
            .put("appVersion", "1.0.0")
            .toString()
    }
}

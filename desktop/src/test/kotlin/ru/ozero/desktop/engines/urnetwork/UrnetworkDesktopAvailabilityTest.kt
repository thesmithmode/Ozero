package ru.ozero.desktop.engines.urnetwork

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UrnetworkDesktopAvailabilityTest {
    @Test
    fun `valid bootstrap is treated as a ready desktop runtime`() {
        val validation = UrnetworkDesktopSessionConfig.validate(VALID_CONFIG)

        assertTrue(validation is UrnetworkDesktopSessionConfig.Validation.Ready)
        val diagnostic = UrnetworkDesktopAvailability.diagnose(VALID_CONFIG, "Linux", "x86_64")

        assertTrue(diagnostic.available)
        assertEquals(UrnetworkDesktopAvailability.Code.HOST_RUNTIME_READY, diagnostic.code)
        assertTrue(diagnostic.message.contains("available"))
    }

    @Test
    fun `valid bootstrap is available on both supported desktop targets`() {
        listOf("Linux", "Windows 11").forEach { osName ->
            val diagnostic = UrnetworkDesktopAvailability.diagnose(VALID_CONFIG, osName, "amd64")

            assertTrue(diagnostic.available, osName)
            assertEquals(UrnetworkDesktopAvailability.Code.HOST_RUNTIME_READY, diagnostic.code, osName)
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
    fun `missing payload uses the native auth bootstrap at connect time`() {
        val diagnostic = UrnetworkDesktopAvailability.diagnose(null, "Linux", "x86_64")

        assertEquals(UrnetworkDesktopAvailability.Code.HOST_RUNTIME_READY, diagnostic.code)
        assertTrue(diagnostic.available)
    }

    @Test
    fun `unsupported platform remains unavailable even with a valid bootstrap`() {
        val diagnostic = UrnetworkDesktopAvailability.diagnose(VALID_CONFIG, "macOS", "aarch64")

        assertEquals(UrnetworkDesktopAvailability.Code.UNSUPPORTED_PLATFORM, diagnostic.code)
        assertEquals("macOS aarch64", diagnostic.target)
        assertFalse(diagnostic.available)
    }

    @Test
    fun `desktop capability reports an integrated host runtime`() {
        val capability = UrnetworkDesktopCapability.HOST_RUNTIME

        assertTrue(capability.preferencesModelAvailable)
        assertFalse(capability.profileImportAvailable)
        assertTrue(capability.runtimeBuildStageAvailable)
        assertTrue(capability.runtimeAvailable)
        assertTrue(capability.canConnect)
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

package ru.ozero.desktop.engines.urnetwork

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.json.JSONObject

class UrnetworkDesktopSessionConfigTest {
    @Test
    fun `accepts complete official runtime payload without exposing fields in diagnostics`() {
        val result = UrnetworkDesktopSessionConfig.validate(validPayload())

        val ready = assertInstanceOf(UrnetworkDesktopSessionConfig.Validation.Ready::class.java, result)
        assertEquals("jwt.redacted-test-value", ready.config.clientJwtForRuntime())
        assertEquals(NETWORK_SPACE, ready.config.networkSpaceJsonForRuntime())
        assertEquals("instance-42", ready.config.instanceIdForRuntime())
        assertEquals("1.2.3", ready.config.appVersionForRuntime())
        assertFalse(ready.config.toString().contains("redacted-test-value"))
        assertFalse(ready.config.toString().contains("node.example"))
    }

    @Test
    fun `reports required authentication and runtime fields`() {
        val result = UrnetworkDesktopSessionConfig.validate("{}")

        val rejected = assertInstanceOf(UrnetworkDesktopSessionConfig.Validation.Rejected::class.java, result)
        assertEquals(UrnetworkDesktopSessionConfig.DiagnosticCode.MISSING_AUTH_FIELDS, rejected.diagnostic.code)
        assertEquals(listOf("clientJwt"), rejected.diagnostic.missingAuthenticationFields)
        assertTrue(rejected.diagnostic.missingRuntimeFields.containsAll(listOf("networkSpaceJson", "instanceId", "appVersion")))
        assertFalse(rejected.diagnostic.canStart)
    }

    @Test
    fun `rejects an invalid network-space envelope and does not echo it`() {
        val privateValue = "private-bootstrap-secret"
        val payload = JSONObject(validPayload()).put("networkSpaceJson", privateValue).toString()

        val result = UrnetworkDesktopSessionConfig.validate(payload)

        val rejected = assertInstanceOf(UrnetworkDesktopSessionConfig.Validation.Rejected::class.java, result)
        assertEquals(UrnetworkDesktopSessionConfig.DiagnosticCode.INVALID_FIELD, rejected.diagnostic.code)
        assertEquals(listOf("networkSpaceJson"), rejected.diagnostic.invalidFields)
        assertFalse(rejected.diagnostic.message.contains(privateValue))
    }

    @Test
    fun `rejects unknown fields instead of retaining caller supplied secrets`() {
        val payload = JSONObject(validPayload()).put("extraCredential", "must-not-echo").toString()

        val result = UrnetworkDesktopSessionConfig.validate(payload)

        val rejected = assertInstanceOf(UrnetworkDesktopSessionConfig.Validation.Rejected::class.java, result)
        assertEquals(UrnetworkDesktopSessionConfig.DiagnosticCode.UNKNOWN_FIELD, rejected.diagnostic.code)
        assertFalse(rejected.diagnostic.message.contains("must-not-echo"))
    }

    @Test
    fun `diagnostic keeps runtime unavailable until tunnel adapter exists`() {
        val diagnostic = UrnetworkDesktopAvailability.diagnose(validPayload(), "Linux", "x86_64")

        assertEquals(UrnetworkDesktopAvailability.Code.HOST_RUNTIME_MISSING, diagnostic.code)
        assertFalse(diagnostic.available)
        assertTrue(diagnostic.message.contains("tunnel adapter"))
    }

    private fun validPayload(): String = JSONObject()
        .put("clientJwt", "jwt.redacted-test-value")
        .put("networkSpaceJson", NETWORK_SPACE)
        .put("instanceId", "instance-42")
        .put("appVersion", "1.2.3")
        .toString()

    private companion object {
        const val NETWORK_SPACE = "{\"key\":{\"host_name\":\"node.example\"},\"values\":{}}"
    }
}

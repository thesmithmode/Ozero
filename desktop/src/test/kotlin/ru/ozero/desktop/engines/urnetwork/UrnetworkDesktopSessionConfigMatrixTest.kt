package ru.ozero.desktop.engines.urnetwork

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UrnetworkDesktopSessionConfigMatrixTest {
    @Test
    fun `blank payload reports all missing fields and malformed json is redacted`() {
        listOf(null, "", " \n\t ").forEach { input ->
            val diagnostic = rejected(input).diagnostic
            assertEquals(UrnetworkDesktopSessionConfig.DiagnosticCode.MISSING_AUTH_FIELDS, diagnostic.code)
            assertEquals(listOf("clientJwt"), diagnostic.missingAuthenticationFields)
            assertEquals(listOf("appVersion", "instanceId", "networkSpaceJson"), diagnostic.missingRuntimeFields)
        }

        val secret = "jwt-secret-should-not-be-echoed"
        val diagnostic = rejected("{invalid-$secret").diagnostic
        assertEquals(UrnetworkDesktopSessionConfig.DiagnosticCode.INVALID_JSON, diagnostic.code)
        assertFalse(diagnostic.message.contains(secret))
    }

    @Test
    fun `reports each missing runtime field without misclassifying authentication`() {
        val base = JSONObject().put("clientJwt", "client-token")
        listOf("networkSpaceJson", "instanceId", "appVersion").forEach { missing ->
            val payload = JSONObject(base.toString())
            listOf("networkSpaceJson", "instanceId", "appVersion")
                .filter { it != missing }
                .forEach { field -> payload.put(field, validField(field)) }

            val diagnostic = rejected(payload.toString()).diagnostic
            assertEquals(UrnetworkDesktopSessionConfig.DiagnosticCode.MISSING_RUNTIME_FIELDS, diagnostic.code)
            assertTrue(diagnostic.missingAuthenticationFields.isEmpty())
            assertEquals(listOf(missing), diagnostic.missingRuntimeFields)
        }
    }

    @Test
    fun `rejects wrong json types for every required field`() {
        listOf("clientJwt", "networkSpaceJson", "instanceId", "appVersion").forEach { field ->
            val input = JSONObject(payload())
            input.put(field, JSONObject().put("unexpected", true))
            val diagnostic = rejected(input.toString()).diagnostic
            assertEquals(UrnetworkDesktopSessionConfig.DiagnosticCode.INVALID_FIELD, diagnostic.code)
            assertEquals(listOf(field), diagnostic.invalidFields)
        }
    }

    @Test
    fun `client token rejects whitespace controls and length overflow`() {
        listOf("has space", "line\nbreak", "tab\tvalue", "control\u0001value").forEach { token ->
            val diagnostic = rejected(payload(clientJwt = token)).diagnostic
            assertEquals(listOf("clientJwt"), diagnostic.invalidFields)
        }
        assertReady(payload(clientJwt = "t".repeat(16_384)))
        assertEquals(
            listOf("clientJwt"),
            rejected(payload(clientJwt = "t".repeat(16_385))).diagnostic.invalidFields,
        )
    }

    @Test
    fun `identifier and app version boundaries reject controls and overflow`() {
        assertReady(payload(instanceId = "i".repeat(256), appVersion = "v".repeat(128)))
        assertEquals(listOf("instanceId"), rejected(payload(instanceId = "i".repeat(257))).diagnostic.invalidFields)
        assertEquals(listOf("appVersion"), rejected(payload(appVersion = "v".repeat(129))).diagnostic.invalidFields)
        assertEquals(listOf("instanceId"), rejected(payload(instanceId = "id\u0000")).diagnostic.invalidFields)
        assertEquals(listOf("appVersion"), rejected(payload(appVersion = "v\n1")).diagnostic.invalidFields)
        val blankIdentifier = rejected(payload(instanceId = "  ")).diagnostic
        assertEquals(UrnetworkDesktopSessionConfig.DiagnosticCode.MISSING_RUNTIME_FIELDS, blankIdentifier.code)
        assertEquals(listOf("instanceId"), blankIdentifier.missingRuntimeFields)
    }

    @Test
    fun `network space requires key values and a nonblank host name`() {
        listOf(
            "{}",
            "[]",
            "{\"key\":null,\"values\":{}}",
            "{\"key\":{},\"values\":{}}",
            "{\"key\":{\"host_name\":\" \"},\"values\":{}}",
            "{\"key\":{\"host_name\":2},\"values\":{}}",
            "{\"key\":{\"host_name\":\"node.example\"},\"values\":null}",
            "{\"key\":{\"host_name\":\"node.example\"},\"values\":[]}",
        ).forEach { network ->
            assertEquals(
                listOf("networkSpaceJson"),
                rejected(payload(networkSpaceJson = network)).diagnostic.invalidFields,
            )
        }
    }

    @Test
    fun `network space env name supports omitted null and strings but rejects other types`() {
        listOf(
            "{\"key\":{\"host_name\":\"node.example\"},\"values\":{}}",
            "{\"key\":{\"host_name\":\"node.example\",\"env_name\":null},\"values\":{}}",
            "{\"key\":{\"host_name\":\"node.example\",\"env_name\":\"staging\"},\"values\":{}}",
        ).forEach { assertReady(payload(networkSpaceJson = it)) }
        assertEquals(
            listOf("networkSpaceJson"),
            rejected(
                payload(
                    networkSpaceJson = "{\"key\":{\"host_name\":\"node.example\",\"env_name\":4},\"values\":{}}",
                ),
            ).diagnostic.invalidFields,
        )
    }

    @Test
    fun `network space accepts exact byte limit and rejects one byte over`() {
        val prefix = "{\"key\":{\"host_name\":\"n\"},\"values\":{\"pad\":\""
        val suffix = "\"}}"
        val paddingSize = 1_048_576 - prefix.toByteArray().size - suffix.toByteArray().size
        val exactLimit = prefix + "x".repeat(paddingSize) + suffix
        assertEquals(1_048_576, exactLimit.toByteArray().size)
        assertReady(payload(networkSpaceJson = exactLimit))
        assertEquals(
            listOf("networkSpaceJson"),
            rejected(payload(networkSpaceJson = exactLimit + " ")).diagnostic.invalidFields,
        )
    }

    private fun assertReady(value: String) {
        val ready = assertInstanceOf(UrnetworkDesktopSessionConfig.Validation.Ready::class.java, validate(value))
        assertFalse(ready.config.toString().contains("client-token"))
    }

    private fun rejected(value: String?): UrnetworkDesktopSessionConfig.Validation.Rejected =
        assertInstanceOf(UrnetworkDesktopSessionConfig.Validation.Rejected::class.java, validate(value))

    private fun validate(value: String?): UrnetworkDesktopSessionConfig.Validation =
        UrnetworkDesktopSessionConfig.validate(value)

    private fun payload(
        clientJwt: String = "client-token",
        networkSpaceJson: String = NETWORK_SPACE,
        instanceId: String = "instance-1",
        appVersion: String = "1.0.0",
    ): String = JSONObject()
        .put("clientJwt", clientJwt)
        .put("networkSpaceJson", networkSpaceJson)
        .put("instanceId", instanceId)
        .put("appVersion", appVersion)
        .toString()

    private fun validField(field: String): String = when (field) {
        "networkSpaceJson" -> NETWORK_SPACE
        "instanceId" -> "instance-1"
        else -> "1.0.0"
    }

    private companion object {
        const val NETWORK_SPACE = "{\"key\":{\"host_name\":\"node.example\"},\"values\":{}}"
    }
}

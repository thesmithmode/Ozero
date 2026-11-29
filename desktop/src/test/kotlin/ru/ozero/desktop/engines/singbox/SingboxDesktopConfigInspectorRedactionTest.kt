package ru.ozero.desktop.engines.singbox

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class SingboxDesktopConfigInspectorRedactionTest {
    @Test
    fun inspectionToStringDoesNotExposeSourceJsonOrSensitiveFields() {
        val privateKey = "SINGBOX_PRIVATE_KEY_TEST_SENTINEL"
        val license = "SINGBOX_LICENSE_TEST_SENTINEL"
        val sourceJson = """
            {
              "inbounds": [{"type": "socks", "listen": "127.0.0.1", "listen_port": 1080}],
              "outbounds": [{
                "type": "wireguard",
                "server": "upstream.example",
                "server_port": 51820,
                "private_key": "$privateKey",
                "license": "$license"
              }]
            }
        """.trimIndent()

        val inspection = SingboxDesktopConfigInspector.inspect(sourceJson)

        assertDoesNotContain(inspection.toString(), sourceJson, privateKey, license)
    }

    @Test
    fun malformedJsonErrorDoesNotExposeInputOrParserCause() {
        val privateKey = "SINGBOX_PRIVATE_KEY_MALFORMED_SENTINEL"
        val license = "SINGBOX_LICENSE_MALFORMED_SENTINEL"
        val invalidValue = "SINGBOX_INVALID_JSON_VALUE_SENTINEL"
        val sourceJson = """
            {
              "inbounds": [],
              "private_key": "$privateKey",
              "license": "$license",
              "broken": "$invalidValue
        """.trimIndent()

        val failure = assertThrows(IllegalArgumentException::class.java) {
            SingboxDesktopConfigInspector.inspect(sourceJson)
        }

        assertFalse(failure.cause != null, "Malformed JSON parser details must not be retained")
        assertDoesNotContain(throwableText(failure), sourceJson, privateKey, license, invalidValue)
    }

    @Test
    fun semanticValidationErrorDoesNotExposeInputJsonOrCredentials() {
        val password = "SINGBOX_SOCKS_PASSWORD_TEST_SENTINEL"
        val privateKey = "SINGBOX_PRIVATE_KEY_VALID_JSON_SENTINEL"
        val license = "SINGBOX_LICENSE_VALID_JSON_SENTINEL"
        val sourceJson = """
            {
              "inbounds": [{
                "type": "socks",
                "listen": "127.0.0.1",
                "listen_port": 1080,
                "password": "$password"
              }],
              "outbounds": [{
                "type": "wireguard",
                "server": "upstream.example",
                "private_key": "$privateKey",
                "license": "$license"
              }]
            }
        """.trimIndent()

        val failure = assertThrows(IllegalArgumentException::class.java) {
            SingboxDesktopConfigInspector.inspect(sourceJson)
        }

        assertDoesNotContain(throwableText(failure), sourceJson, password, privateKey, license)
    }

    @Test
    fun invalidEndpointErrorDoesNotExposeSourceJsonOrHostname() {
        val sensitiveHost = "SINGBOX_PRIVATE_KEY_TEST_SENTINEL!"
        val license = "SINGBOX_LICENSE_INVALID_HOST_SENTINEL"
        val sourceJson = """
            {
              "inbounds": [{"type": "socks", "listen": "127.0.0.1", "listen_port": 1080}],
              "outbounds": [{"type": "wireguard", "server": "$sensitiveHost", "license": "$license"}]
            }
        """.trimIndent()

        val failure = assertThrows(IllegalArgumentException::class.java) {
            SingboxDesktopConfigInspector.inspect(sourceJson)
        }

        assertFalse(failure.cause != null, "Endpoint parser details must not be retained")
        assertDoesNotContain(throwableText(failure), sourceJson, sensitiveHost, license)
    }

    private fun assertDoesNotContain(rendered: String, vararg sensitiveValues: String) {
        sensitiveValues.forEach { value ->
            assertFalse(rendered.contains(value), "Redacted rendering must not contain sensitive input")
        }
    }

    private fun throwableText(failure: Throwable): String = buildString {
        var current: Throwable? = failure
        repeat(8) {
            val throwable = current ?: return@repeat
            append(throwable.toString()).append('\n')
            throwable.message?.let { append(it).append('\n') }
            current = throwable.cause
        }
    }
}

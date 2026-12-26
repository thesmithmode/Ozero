package ru.ozero.desktop.vpn.linux

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperSessionBrokerResponseEnvelopeTest {
    @Test
    fun `malformed helper response envelopes fail pending start without unsafe retry IPC`() {
        verifyMalformedResponses(awaitExitBeforeFlush = false)
    }

    @Test
    fun `protocol failure survives shutdown closing the writer during flush`() {
        verifyMalformedResponses(awaitExitBeforeFlush = true)
    }

    private fun verifyMalformedResponses(awaitExitBeforeFlush: Boolean) {
        val malformedResponses = listOf(
            InvalidResponse("invalid request identity") { _ ->
                JSONObject().put("requestId", "invalid").put("ok", true).put("result", JSONObject())
            },
            InvalidResponse("response has no status") { requestId ->
                JSONObject().put("requestId", requestId).put("ok", "yes").put("result", JSONObject())
            },
            InvalidResponse("invalid error response") { requestId ->
                JSONObject()
                    .put("requestId", requestId)
                    .put("ok", false)
                    .put("error", "safe error")
                    .put("unexpected", "private response data")
            },
            InvalidResponse("invalid error response") { requestId ->
                JSONObject().put("requestId", requestId).put("ok", false).put("error", 42)
            },
            InvalidResponse("invalid error response") { requestId ->
                JSONObject().put("requestId", requestId).put("ok", false)
            },
            InvalidResponse("invalid error response") { requestId ->
                JSONObject()
                    .put("requestId", requestId)
                    .put("ok", false)
                    .put("error", "safe error")
                    .put("error_code", 7)
                    .put("error_params", JSONObject())
            },
            InvalidResponse("invalid error parameters") { requestId ->
                JSONObject()
                    .put("requestId", requestId)
                    .put("ok", false)
                    .put("error", "safe error")
                    .put("error_code", "HELPER_FAILED")
                    .put("error_params", JSONArray())
            },
            InvalidResponse("unsupported error code") { requestId ->
                JSONObject()
                    .put("requestId", requestId)
                    .put("ok", false)
                    .put("error", "safe error")
                    .put("error_code", "UNRECOGNIZED_ERROR")
                    .put("error_params", JSONObject())
            },
            InvalidResponse("invalid operation result") { requestId ->
                JSONObject().put("requestId", requestId).put("ok", true).put("result", "not-an-object")
            },
            InvalidResponse("invalid operation result") { requestId ->
                JSONObject()
                    .put("requestId", requestId)
                    .put("ok", true)
                    .put("result", JSONObject())
                    .put("unexpected", "private response data")
            },
        )

        malformedResponses.forEachIndexed { index, malformed ->
            val process = FakeBrokerProcess(
                responseOverride = { request -> malformed.create(request.getString("requestId")) },
                awaitExitBeforeFlush = awaitExitBeforeFlush,
            )
            val client = LinuxHelperSessionBrokerClient(
                launchBroker = { process },
                expectedUid = { 1000L },
                startupTimeoutMillis = 2_000,
                defaultRequestTimeoutMillis = if (awaitExitBeforeFlush) 10_000 else 2_000,
                shutdownTimeoutMillis = 100,
            )

            try {
                val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                    client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
                }

                assertTrue(failure.message.orEmpty().contains(malformed.expectedMessage)) {
                    "Envelope $index expected '${malformed.expectedMessage}', got '${failure.message}'"
                }
                assertFalse(failure.helperDidNotRun)
                assertFalse(failure.message.orEmpty().contains("private response data"))
                assertEquals(1, process.requestCount.get())
            } finally {
                client.close()
            }
            assertEquals(0, process.destroyCalls.get())
            assertFalse(process.isAlive)
        }
    }

    @Test
    fun `legacy and structured dependency failures map to safe dependency guidance`() {
        val legacyProcess = FakeBrokerProcess(startError = "resolvectl is unavailable")
        val legacyClient = newClient(legacyProcess)
        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                legacyClient.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
            }
            assertEquals(LinuxHelperDependency.DNS_RESOLVER, failure.missingDependency)
            assertTrue(failure.message.orEmpty().contains("sudo systemctl enable --now systemd-resolved"))
        } finally {
            legacyClient.close()
        }

        val structuredProcess = FakeBrokerProcess(
            startError = "dependency missing",
            startErrorCode = "DEPENDENCY_MISSING",
            startErrorParams = JSONObject().put("dependency", "iproute2"),
        )
        val structuredClient = newClient(structuredProcess)
        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                structuredClient.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
            }
            assertEquals(LinuxHelperDependency.IPROUTE2, failure.missingDependency)
            assertTrue(failure.message.orEmpty().contains("sudo apt install iproute2"))
            assertEquals("DEPENDENCY_MISSING", failure.errorCode)
        } finally {
            structuredClient.close()
        }
    }

    @Test
    fun `engine start failures carry a validated engine name and specific guidance`() {
        val cases = listOf(
            Triple("ENGINE_START_FAILED", JSONObject().put("engine", "warp"), "WARP (AmneziaWG)"),
            Triple("WARP_HANDSHAKE_TIMEOUT", JSONObject(), "рукопожатие"),
            Triple("ENGINE_START_FAILED", JSONObject().put("engine", "unknown-engine"), "unsupported error code"),
            Triple(
                "ENGINE_START_FAILED",
                JSONObject().put("engine", "warp").put("extra", "x"),
                "unsupported error code",
            ),
        )
        for ((code, params, expected) in cases) {
            val process = FakeBrokerProcess(startError = "failed", startErrorCode = code, startErrorParams = params)
            val client = newClient(process)
            try {
                val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                    client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
                }
                assertTrue(failure.message.orEmpty().contains(expected)) { "$code $params -> ${failure.message}" }
                if (code == "WARP_HANDSHAKE_TIMEOUT") {
                    assertTrue(failure.message.orEmpty().contains("Причина не установлена"))
                    assertFalse(failure.message.orEmpty().contains("Cloudflare"))
                }
            } finally {
                client.close()
            }
        }
    }

    private fun newClient(process: FakeBrokerProcess) = LinuxHelperSessionBrokerClient(
        launchBroker = { process },
        expectedUid = { 1000L },
        startupTimeoutMillis = 2_000,
        defaultRequestTimeoutMillis = 2_000,
        shutdownTimeoutMillis = 100,
    )

    private data class InvalidResponse(
        val expectedMessage: String,
        val create: (String) -> JSONObject,
    )
}

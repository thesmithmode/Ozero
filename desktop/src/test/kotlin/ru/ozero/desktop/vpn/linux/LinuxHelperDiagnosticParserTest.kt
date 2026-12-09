package ru.ozero.desktop.vpn.linux

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LinuxHelperDiagnosticParserTest {
    @Test
    fun `parser rejects invalid context and stack metadata`() {
        fun frame() = JSONObject()
            .put("event", "diagnostic")
            .put("version", 1)
            .put("operation", "request")
            .put("type", "HelperError")
            .put("message", "request failed")
            .put("stack", JSONArray())

        val invalidFrames = listOf(
            frame().put("requestId", "12345678-1234-1234-1234-123456789abc"),
            frame().put("mode", "hev"),
            frame().put("operation", "unknown"),
            frame().put("version", 1.5),
            frame().put("type", "Unsupported Error"),
            frame().put("message", "é".repeat(5_000)),
            frame().put("stack", JSONObject()),
            frame().put(
                "stack",
                JSONArray().put(
                    JSONObject()
                        .put("file", "../")
                        .put("line", 1)
                        .put("function", "start_lease"),
                ),
            ),
            frame().put(
                "stack",
                JSONArray().put(
                    JSONObject()
                        .put("file", "helper.py")
                        .put("line", 1.5)
                        .put("function", "start_lease"),
                ),
            ),
            frame().put("unexpected", true),
        )

        assertTrue(invalidFrames.all { parseLinuxHelperDiagnosticFrame(it.toString()) == null })
    }
}

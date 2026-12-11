package ru.ozero.desktop.vpn.linux

import java.io.ByteArrayInputStream
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LinuxHelperDiagnosticBoundaryMatrixTest {
    @Test
    fun `diagnostic parser accepts optional context only as a complete valid pair`() {
        val validRequest = frame().put("requestId", "12345678-1234-1234-1234-123456789abc").put("mode", "hev")
        val validNullContext = frame().put("requestId", JSONObject.NULL).put("mode", JSONObject.NULL)

        assertNotNull(parseLinuxHelperDiagnosticFrame(validRequest.toString()))
        assertNotNull(parseLinuxHelperDiagnosticFrame(validNullContext.toString()))
        assertNull(parseLinuxHelperDiagnosticFrame(frame().put("requestId", "bad").put("mode", "hev").toString()))
        assertNull(parseLinuxHelperDiagnosticFrame(frame().put("requestId", JSONObject.NULL).toString()))
        assertNull(parseLinuxHelperDiagnosticFrame(frame().put("mode", JSONObject.NULL).toString()))
        val unknownMode = frame().put("mode", "unknown").put("requestId", JSONObject.NULL)
        assertNull(parseLinuxHelperDiagnosticFrame(unknownMode.toString()))
        assertNull(parseLinuxHelperDiagnosticFrame(frame().put("requestId", 4).put("mode", "hev").toString()))
    }

    @Test
    fun `diagnostic parser rejects wrong scalar shapes and bounded metadata violations`() {
        val invalid = listOf(
            frame().put("event", "other"),
            frame().put("version", "1"),
            frame().put("version", 2L),
            frame().put("operation", "launch"),
            frame().put("type", ""),
            frame().put("type", "9Failure"),
            frame().put("type", "X".repeat(65)),
            frame().put("message", "m".repeat(513)),
            frame().put("message", "я".repeat(513)),
            frame().put("stack", JSONArray().put(JSONObject().put("file", "x").put("line", 1).put("function", ""))),
            stackFrame(file = "x".repeat(161)),
            stackFrame(function = "bad/func"),
            stackFrame(function = "f".repeat(97)),
            stackFrame(line = -1),
            stackFrame(line = 10_000_001),
            stackFrame(line = 1.5),
            stackFrame(file = "/tmp/"),
            frame().put("extra", true),
        )

        assertTrue(invalid.all { parseLinuxHelperDiagnosticFrame(it.toString()) == null })
        assertNull(parseLinuxHelperDiagnosticFrame("{"))
        assertNull(parseLinuxHelperDiagnosticFrame("x".repeat(8_193)))
    }

    @Test
    fun `diagnostic stream skips oversized and malformed frames then retains valid failure`() {
        val good = frame().put("message", "helper failed").toString()
        val stream = ByteArrayInputStream(("x".repeat(8_193) + "\n{" + "\n" + good + "\n").toByteArray())
        val failures = mutableListOf<Pair<String, Throwable>>()

        drainLinuxHelperDiagnostics(stream, { title, failure -> failures += title to failure })

        assertEquals(1, failures.size)
        assertEquals("Linux helper reported a failed operation", failures.single().first)
        assertTrue(failures.single().second.message.orEmpty().contains("helper failed"))
    }

    @Test
    fun `failure details search wrapped causes safely and dependency hints remain allowlisted`() {
        val nested = IOException(
            "outer",
            IOException(
                "middle",
                LinuxHelperBrokerException(
                    "route conflict", errorCode = "ROUTE_CONFLICT", conflictInterface = "tun0",
                )
            )
        )

        assertEquals("ROUTE_CONFLICT", linuxHelperFailureDetails(nested)?.errorCode)
        assertEquals("tun0", linuxHelperFailureDetails(nested)?.conflictInterface)
        assertNull(linuxHelperFailureDetails(IOException("ordinary")))
        assertNull(linuxHelperInstallHint(IOException("ordinary")))
        assertNotNull(
            linuxHelperInstallHint(
                LinuxHelperBrokerException(
                    "missing dependency", missingDependency = LinuxHelperDependency.NETWORK_MANAGER,
                )
            )
        )
    }

    private fun frame(): JSONObject = JSONObject()
        .put("event", "diagnostic")
        .put("version", 1)
        .put("operation", "request")
        .put("type", "HelperError")
        .put("message", "failure")
        .put("stack", JSONArray())

    private fun stackFrame(
        file: String = "helper.py",
        function: String = "start_lease",
        line: Number = 1,
    ): JSONObject = frame().put(
        "stack",
        JSONArray().put(JSONObject().put("file", file).put("function", function).put("line", line)),
    )
}

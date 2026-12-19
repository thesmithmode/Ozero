package ru.ozero.desktop.vpn.linux

import java.io.ByteArrayInputStream
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopLogStore

class LinuxHelperEngineLogMatrixTest {
    @Test
    fun `both supported severities preserve valid component boundaries`() {
        val components = listOf("A", "sing-box", "9" + "x".repeat(47))
        val accepted = mutableListOf<Triple<DesktopLogStore.Level, String, String>>()
        val frames = components.flatMap { component ->
            listOf("WARN", "ERROR").map { level -> frame(level, component, "diagnostic") }
        }

        drainLinuxHelperDiagnostics(
            input = encoded(frames),
            recordFailure = { _, _ -> error("unexpected broker failure") },
            recordEngineLog = { level: DesktopLogStore.Level, component: String, message: String ->
                accepted += Triple(level, component, message)
            },
        )

        assertEquals(6, accepted.size)
        assertEquals(
            components.flatMap { component ->
                listOf(
                    Triple(DesktopLogStore.Level.WARN, component, "diagnostic"),
                    Triple(DesktopLogStore.Level.ERROR, component, "diagnostic"),
                )
            },
            accepted
        )
    }

    @Test
    fun `unsupported level schema component and message shapes are ignored`() {
        val invalidFrames = listOf(
            frame("INFO", "sing-box", "message"),
            frame("warn", "sing-box", "message"),
            frame("WARN", "", "message"),
            frame("WARN", "_invalid", "message"),
            frame("WARN", "-invalid", "message"),
            frame("WARN", "invalid/component", "message"),
            frame("WARN", "x".repeat(49), "message"),
            frame("WARN", "sing-box", ""),
            frame("WARN", "sing-box", "x".repeat(513)),
            frame("WARN", "sing-box", "я".repeat(513)),
            frame("WARN", "sing-box", 7),
            frame("WARN", "sing-box", JSONObject.NULL),
            frame("WARN", "sing-box", "message").put("extra", "field"),
            frame("WARN", "sing-box", "message").put("event", "diagnostic"),
            frame("WARN", "sing-box", "message").put("version", 2),
        )
        var logs = 0
        var failures = 0

        drain(
            invalidFrames,
            onLog = { _, _, _ -> logs++ },
            onFailure = { _, _ -> failures++ },
        )

        assertEquals(0, logs)
        assertEquals(0, failures)
    }

    @Test
    fun `log frames require integer version and text component before accepting later logs`() {
        val frames = listOf(
            frame("WARN", "HEV", "string version").put("version", "1"),
            frame("WARN", "HEV", "fractional version").put("version", 1.5),
            frame("WARN", "HEV", "overflow version").put("version", 4_294_967_297L),
            frame("ERROR", "HEV", "boolean component").put("component", true),
            frame("ERROR", "HEV", "numeric component").put("component", 1),
            frame("WARN", "HEV", "recovered"),
        )
        val logs = mutableListOf<String>()
        drain(frames, onLog = { _, component, message -> logs += "$component $message" })
        assertEquals(listOf("HEV recovered"), logs)
    }

    @Test
    fun `bounded Unicode messages are accepted and sensitive content is sanitized`() {
        val accepted = mutableListOf<String>()
        val valid = frame(
            "ERROR",
            "sing-box",
            "я".repeat(512),
        )
        val sensitive = frame(
            "WARN",
            "sing-box",
            "connection failed token=secret-token password=secret-password\nretrying",
        )

        drainLinuxHelperDiagnostics(
            input = encoded(listOf(valid, sensitive)),
            recordFailure = { _, _ -> error("unexpected broker failure") },
            recordEngineLog = { _: DesktopLogStore.Level, _: String, message: String -> accepted += message },
        )

        assertEquals(2, accepted.size)
        assertEquals("я".repeat(512), accepted[0])
        assertTrue(accepted[1].contains("token=<redacted>"))
        assertTrue(accepted[1].contains("password=<redacted>"))
        assertTrue(accepted[1].contains("retrying"))
        assertFalse(accepted[1].contains("secret-token"))
        assertFalse(accepted[1].contains("secret-password"))
        assertFalse(accepted[1].contains('\n'))
    }

    @Test
    fun `callback failure does not stop draining later engine logs or remote diagnostics`() {
        val first = frame("WARN", "sing-box", "first")
        val second = frame("ERROR", "sing-box", "second")
        val diagnostic = JSONObject()
            .put("event", "diagnostic")
            .put("version", 1)
            .put("operation", "request")
            .put("type", "HelperError")
            .put("message", "remote failure")
            .put("stack", org.json.JSONArray())
        val logged = mutableListOf<String>()
        val failures = mutableListOf<String>()

        drain(
            listOf(first, second, diagnostic),
            onLog = { _, _, message ->
                if (message == "first") throw IllegalStateException("log sink unavailable")
                logged += message
            },
            onFailure = { title, failure -> failures += "$title: ${failure.message}" },
        )

        assertEquals(listOf("second"), logged)
        assertEquals(1, failures.size)
        assertTrue(failures.single().contains("Linux helper reported a failed operation"))
        assertTrue(failures.single().contains("remote failure"))
    }

    @Test
    fun `CRLF and unterminated final frame are both drained`() {
        val lines = listOf(frame("WARN", "one", "first"), frame("ERROR", "two", "last"))
        val bytes = (lines[0].toString() + "\r\n" + lines[1].toString()).toByteArray()
        val logs = mutableListOf<String>()

        drain(ByteArrayInputStream(bytes), { _, _, message -> logs += message })

        assertEquals(listOf("first", "last"), logs)
    }

    private fun drain(
        frames: List<JSONObject>,
        onLog: (DesktopLogStore.Level, String, String) -> Unit,
        onFailure: (String, Throwable) -> Unit = { _, _ -> error("unexpected broker failure") },
    ) = drain(encoded(frames), onLog, onFailure)

    private fun encoded(frames: List<JSONObject>) =
        ByteArrayInputStream(frames.joinToString("\n", postfix = "\n") { it.toString() }.toByteArray())

    private fun drain(
        input: ByteArrayInputStream,
        onLog: (DesktopLogStore.Level, String, String) -> Unit,
        onFailure: (String, Throwable) -> Unit = { _, _ -> error("unexpected broker failure") },
    ) = drainLinuxHelperDiagnostics(input, onFailure, onLog)

    private fun frame(level: String, component: String, message: Any): JSONObject = JSONObject()
        .put("event", "engine_log")
        .put("version", 1)
        .put("level", level)
        .put("component", component)
        .put("message", message)
}

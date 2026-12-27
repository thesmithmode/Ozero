package ru.ozero.desktop.vpn.linux

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LinuxHelperDiagnosticStreamContractTest {
    @Test
    fun `diagnostic stream skips concatenated objects and invalid UTF8 inside messages`() {
        val remote = frame()
        val log = JSONObject().put("event", "engine_log").put("version", 1)
            .put("component", "Warp").put("level", "WARN").put("message", "retry")
        val prefix = "$remote$log\n$log$remote\n".toByteArray()
        val malformed = log.toString().replace("retry", "@").toByteArray().apply {
            this[indexOf('@'.code.toByte())] = 0xff.toByte()
        }
        val stream = prefix + malformed + "\n$log \t\n$remote\r\n".toByteArray()
        val failures = mutableListOf<Throwable>()
        val messages = mutableListOf<String>()
        drainLinuxHelperDiagnostics(
            stream.inputStream(),
            { _, failure -> failures += failure },
            { _, _, message -> messages += message },
        )

        assertEquals(listOf("retry"), messages)
        assertTrue(failures.single().message.orEmpty().contains("Remote helper start"))
    }

    @Test
    fun `invalid UTF8 expansion and oversized lines cannot obscure the next valid diagnostic`() {
        val invalid = ByteArray(3_000) { 0xff.toByte() }
        val tail = "\n\n${"x".repeat(9_000)}\n${frame()}\r\n".toByteArray()
        val failures = mutableListOf<Throwable>()

        drainLinuxHelperDiagnostics((invalid + tail).inputStream(), { _, failure -> failures += failure })

        assertTrue(failures.single().message.orEmpty().contains("Remote helper start"))
    }

    @Test
    fun `failure to report a broken diagnostic stream stays isolated`() {
        val cause = IOException("closed")
        val input = object : java.io.InputStream() {
            override fun read(): Int = throw cause
        }
        val failures = mutableListOf<Throwable>()

        drainLinuxHelperDiagnostics(input, { _, failure ->
            failures += failure
            throw IOException("log unavailable")
        })

        assertEquals(cause, failures.single().cause)
    }

    @Test
    fun `a failed diagnostic sink does not hide later failures or create a stream error`() {
        val first = frame().put("message", "first")
        val second = frame().put("message", "second")
        val attempts = mutableListOf<String>()
        drainLinuxHelperDiagnostics("$first\n$second".byteInputStream(), { title, failure ->
            attempts += "$title: ${failure.message}"
            if (attempts.size == 1) throw IOException("temporary log failure")
        })
        assertEquals(
            listOf("first", "second").map {
                "Linux helper reported a failed operation: Remote helper start failed: HelperError: $it"
            },
            attempts,
        )
    }

    @Test
    fun `both byte budget and exact JSON field types apply to remote failures`() {
        val invalid = listOf(
            frame().put("event", true),
            frame().put("version", 1.5),
            frame().put("version", Long.MAX_VALUE),
            frame().put("operation", 42),
            frame().put("type", false),
            frame().put("message", JSONObject.NULL),
            frame().put("stack", JSONObject()),
            frame().put("requestId", JSONObject.NULL).put("mode", 1),
            frame().put("stack", JSONArray().put("trace")),
            frame().put("stack", JSONArray().put(stack().put("extra", true))),
            frame().put("stack", JSONArray().put(stack().put("file", 5))),
            frame().put("stack", JSONArray().put(stack().put("function", false))),
            frame().put("stack", JSONArray().put(stack().put("line", "1"))),
            frame().put("stack", JSONArray().put(stack().put("line", Long.MAX_VALUE))),
            frame().put("stack", JSONArray().put(stack().put("file", "bad name"))),
            frame().put("stack", JSONArray(List(13) { stack() })),
        )
        invalid.forEach { assertNull(parseLinuxHelperDiagnosticFrame(it.toString()), it.toString()) }
        val wide = frame().put("message", "界".repeat(3000)).toString()
        assertTrue(wide.length < 8192 && wide.toByteArray().size > 8192)
        assertNull(parseLinuxHelperDiagnosticFrame(wide))
    }

    @Test
    fun `boundary length messages and remote stacks survive CRLF and end of stream`() {
        val stack = JSONArray(
            List(12) { index ->
                stack().put("line", if (index == 0) 0 else 10_000_000).put("function", "f".repeat(96))
            },
        )
        val first = frame().put("stack", stack).put("message", "a".repeat(512)).put("type", "X".repeat(64))
        val last = frame().put("operation", "stop")
        val failures = mutableListOf<Throwable>()

        drainLinuxHelperDiagnostics("\r\n$first\r\n$last".byteInputStream(), { _, failure -> failures += failure })

        assertEquals(2, failures.size)
        val frames = failures.first().stackTrace
        assertEquals(12, frames.size)
        assertEquals("helper.py", frames.first().fileName)
        assertEquals(0, frames.first().lineNumber)
        assertEquals(10_000_000, frames.last().lineNumber)
        assertTrue(failures.last().message.orEmpty().contains("Remote helper stop"))
    }

    @Test
    fun `failed engine logger and oversized unterminated tail do not drop adjacent diagnostics`() {
        val engineLog = JSONObject().put("event", "engine_log").put("version", 1)
            .put("component", "Warp").put("level", "WARN").put("message", "retry")
        val stream = "$engineLog\n${frame()}\n" + "x".repeat(8193)
        val failures = mutableListOf<Throwable>()
        var attempts = 0

        drainLinuxHelperDiagnostics(
            stream.byteInputStream(),
            { _, failure -> failures += failure },
            { _, _, _ ->
                attempts++
                throw IOException("journal unavailable")
            },
        )

        assertEquals(1, attempts)
        assertTrue(failures.single().message.orEmpty().contains("Remote helper start"))
    }

    @Test
    fun `mixed helper diagnostics redact credentials and discard untrusted stack paths and log components`() {
        val injected = "token=private-value"
        val remote = frame().put("message", injected).put(
            "stack",
            JSONArray().put(stack().put("file", "C:\\users" + "\\private-name\\helper.py")),
        )
        val engineLog = JSONObject().put("event", "engine_log").put("version", 1)
            .put("component", "HEV").put("level", "ERROR").put("message", injected)
        val invalid = JSONObject(engineLog.toString()).put("component", "HEV\n$injected")
        val logs = mutableListOf<String>()
        val failures = mutableListOf<Throwable>()

        drainLinuxHelperDiagnostics(
            "$invalid\n$remote\n$engineLog".byteInputStream(),
            { _, failure -> failures += failure },
            { level, component, message -> logs += "$level $component $message" },
        )

        assertEquals(listOf("ERROR HEV token=<redacted>"), logs)
        assertEquals("helper.py", failures.single().stackTrace.single().fileName)
        assertEquals("Remote helper start failed: HelperError: token=<redacted>", failures.single().message)
    }

    private fun frame() = JSONObject()
        .put("event", "diagnostic")
        .put("version", 1)
        .put("operation", "start")
        .put("type", "HelperError")
        .put("message", "operation failed")
        .put("stack", JSONArray())

    private fun stack() = JSONObject().put("file", "lib/helper.py").put("function", "start").put("line", 1)
}

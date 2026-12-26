package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir

class DesktopLogPrivacyRegressionTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `new log files and displayed entries redact short JSON headers cookies and supported tokens`() {
        val path = directory.resolve("desktop.log")
        val store = DesktopLogStore(path)
        val secrets = listOf(
            "json-token", "json-pass", "basic-value", "cookie-one", "cookie-two", "link-key", "escaped-tail",
        )
        val messages = listOf(
            """HTTP 503 {"token":"json-token","password":"json-pass","authorization":"Basic basic-value"}""",
            """{ "password": "escaped\"escaped-tail" }""",
            "Authorization: Basic basic-value, retry=3",
            "Cookie: first=cookie-one; second=cookie-two\nHTTP 503 retry=3",
            "vless://link-key@host.invalid:443, hy2://link-key@host.invalid:443 wg://link-key@host.invalid:443",
            "fptn:YWJjZA==; retry=3 fptnb:YWJjZA==; status=503",
            "FPTN: startup failed; retry=3",
        )
        messages.forEach { store.append(DesktopLogStore.Level.WARN, "FPTN", it) }
        val file = Files.readString(path)
        val displayed = store.readRecent().joinToString("\n")
        for (output in listOf(file, displayed)) {
            secrets.forEach { assertFalse(output.contains(it)) }
            assertFalse(output.contains("host.invalid"))
            assertFalse(output.contains("YWJjZA=="))
            assertTrue(output.contains("HTTP 503"))
            assertTrue(output.contains("retry=3"))
            assertTrue(output.contains("FPTN: startup failed"))
            assertTrue(output.contains("<redacted-uri>"))
        }
    }

    @Test
    fun `legacy display and caught failure trees redact the same synthetic credentials`() {
        val path = directory.resolve("desktop.log")
        val legacy = """legacy {"client_secret":"short-key"} Authorization: Basic short-basic"""
        Files.writeString(path, legacy + "\n")
        val store = DesktopLogStore(path)
        val cause = IOException("Cookie: first=short-one; second=short-two\nroute failed 503")
        store.appendCaughtFailure("Engine", "read failed", IOException(legacy))
        store.appendFailure("Engine", "startup failed", IllegalStateException("fptn:YWJjZA==", cause))
        val displayed = store.readRecent().joinToString("\n")
        for (secret in listOf("short-key", "short-basic", "short-one", "short-two", "YWJjZA==")) {
            assertFalse(displayed.contains(secret))
        }
        assertTrue(displayed.contains("startup failed"))
        assertTrue(displayed.contains("route failed 503"))
        assertTrue(displayed.contains("at ru.ozero.desktop.settings.DesktopLogPrivacyRegressionTest"))
        val newFile = Files.readString(path).substringAfter('\n')
        assertFalse(newFile.contains("short-key"))
        assertFalse(newFile.contains("short-basic"))
        assertFalse(newFile.contains("short-one"))
        assertFalse(newFile.contains("short-two"))
    }

    @Test
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    fun `long incomplete quoted value remains bounded and fully redacted`() {
        val secret = "x".repeat(100_000)
        val sanitized = DesktopLogStore.sanitizeForDisplay("failure 503 {\"password\":\"$secret")
        assertTrue(sanitized.contains("failure 503"))
        assertFalse(sanitized.contains(secret))
    }

    @Test
    fun `quoted proxy credentials and whitespace in FPTN tokens are redacted in every log path`() {
        val path = directory.resolve("desktop.log")
        val proxy = "trojan://a'demo@[2001:db8::1]:443"
        val token = "fptnb: \u2003YW Jj ZA = ="
        val message = "$proxy $token; FPTN: startup failed; retry=3"
        Files.writeString(path, "$message\n")
        val store = DesktopLogStore(path)
        store.append(DesktopLogStore.Level.WARN, "Engine", message)
        store.appendCaughtFailure("Engine", "request failed", IOException(message))
        store.appendFailure("Engine", "startup failed", IOException(message))
        val outputs = listOf(
            Files.readString(path).substringAfter('\n'),
            store.readRecent().joinToString("\n"),
            DesktopLogStore.sanitizeNetworkOutput(message),
        )
        outputs.forEach { output ->
            listOf("a'demo", "2001:db8::1", "YW", "Jj", "ZA").forEach { secret ->
                assertFalse(output.contains(secret), secret)
            }
            assertTrue(output.contains("<redacted-uri>"))
            assertTrue(output.contains("FPTN: startup failed"))
            assertTrue(output.contains("retry=3"))
        }
    }

    @Test
    fun `FPTN spanning URI or cookie boundaries cannot leave token fragments or adjacent secrets`() {
        val file = directory.resolve("crossing.log")
        val store = DesktopLogStore(file)
        val inputs = listOf(
            "https://example.invalid/private?token=fptn:QUJD REVGR0hJ SktMTU5P UFFSU1RV",
            "Cookie: session=fptnb:QUJD\r\n REVGR0hJ SktMTU5P UFFSU1RV; password=demo-pass",
            "https://example.invalid/private?token=fptn:QUJD REVGR0hJ Bearer _demo_value",
            "https://example.invalid/private?token=fptn:QUJD REVGR0hJ password=demo-pass",
            "https://example.invalid/private?token=fptn:QUJD REVGR0hJ fptnb:SktMTU5P UFFSU1RV",
            "fptn:QUJD REVGR0hJ trojan://a'quoted-secret@host.invalid:443",
        )
        val secrets = listOf("QUJD", "REVGR0hJ", "SktMTU5P", "UFFSU1RV", "demo-pass", "_demo_value", "quoted-secret")
        for (input in inputs) {
            val outputs = listOf(
                DesktopLogStore.sanitizeForDisplay(input),
                DesktopLogStore.sanitizeNetworkOutput(input),
            )
            outputs.forEach { output -> secrets.forEach { assertFalse(output.contains(it)) } }
            val network = DesktopLogStore.sanitizeNetworkOutput(input)
            assertFalse(network.contains("private?"))
            if (input.startsWith("https://")) {
                assertTrue(network.startsWith("https srv#"))
            }
            store.appendFailure("test", "failure", IOException(input))
            store.appendCaughtFailure("test", "failure", IOException(input))
        }
        for (output in listOf(Files.readString(file), store.readRecent().joinToString("\n"))) {
            secrets.forEach { assertFalse(output.contains(it)) }
            assertFalse(output.contains("private?"))
        }
    }
}

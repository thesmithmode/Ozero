package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopLogStoreTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `new proxy links are redacted including query secrets`() {
        val out = DesktopLogStore.sanitizeForDisplay("failed anytls://pass@example.org:443?obfs-password=mask")
        assertFalse(out.contains("example.org"))
        assertFalse(out.contains("mask"))
    }

    @Test
    fun `user facing failures are translated while raw details remain available for the log`() {
        val masque = DesktopConnectionDiagnostics.sanitizeMessage(
            "MASQUE startup interrupted",
            "The desktop routing policy failed.",
        )
        val generic = DesktopConnectionDiagnostics.sanitizeMessage(null, "The desktop routing policy failed.")

        assertTrue(masque.contains("Не удалось запустить MASQUE"))
        assertTrue(generic.contains("Не удалось выполнить операцию VPN"))
        assertFalse(masque.contains("startup interrupted"))
    }

    @Test
    fun `connection diagnostics map known failure states and fall back consistently`() {
        val generic = "Не удалось выполнить операцию VPN. Подробности и причина ошибки доступны в журнале."
        val cases = listOf(
            "route conflict" to "Обнаружен конфликт сетевых маршрутов. Отключите другой VPN и повторите подключение.",
            "route overlap" to "Обнаружен конфликт сетевых маршрутов. Отключите другой VPN и повторите подключение.",
            "MASQUE startup failed" to "Не удалось запустить MASQUE. Подробности и причина ошибки доступны в журнале.",
            "ByeDPI unavailable" to
                "Не удалось запустить ByeDPI. Проверьте журнал и убедитесь, что системные зависимости доступны.",
            "HEV startup failed" to
                "Не удалось запустить ByeDPI. Проверьте журнал и убедитесь, что системные зависимости доступны.",
            "sing-box unavailable" to
                "Не удалось запустить sing-box. Подробности и причина ошибки доступны в журнале.",
            "singbox unavailable" to
                "Не удалось запустить sing-box. Подробности и причина ошибки доступны в журнале.",
            "FPTN unavailable" to "Не удалось запустить FPTN. Подробности доступны в журнале.",
            "Opera unavailable" to "Не удалось запустить Opera. Подробности доступны в журнале.",
            "dependency missing" to
                "Необходимый системный компонент недоступен. Установите его и повторите попытку.",
            "component not installed" to
                "Необходимый системный компонент недоступен. Установите его и повторите попытку.",
            "request timeout" to
                "Время ожидания подключения истекло. Проверьте интернет-соединение и повторите попытку.",
            "request timed out" to
                "Время ожидания подключения истекло. Проверьте интернет-соединение и повторите попытку.",
            "connection cancelled" to "Подключение отменено.",
            "operation interrupted" to "Подключение отменено.",
            "system interrupted" to "Подключение отменено.",
            "operating system failure" to generic,
            "cooperative failure" to generic,
            "Ошибка подключения" to generic,
        )

        cases.forEach { (message, expected) ->
            assertEquals(expected, DesktopConnectionDiagnostics.sanitizeMessage(message, "Generic fallback"))
        }
        assertEquals(generic, DesktopConnectionDiagnostics.sanitizeMessage(null, "Generic fallback"))
        assertEquals(generic, DesktopConnectionDiagnostics.sanitizeMessage(" ", "Generic fallback"))
        assertEquals(generic, DesktopConnectionDiagnostics.sanitizeMessage("unmatched error", "Generic fallback"))
    }

    @Test
    fun `connection diagnostics preserve classification priority for overlapping failures`() {
        assertEquals(
            "Обнаружен конфликт сетевых маршрутов. Отключите другой VPN и повторите подключение.",
            DesktopConnectionDiagnostics.sanitizeMessage("MASQUE route conflict timeout", "fallback"),
        )
        assertEquals(
            "Не удалось запустить MASQUE. Подробности и причина ошибки доступны в журнале.",
            DesktopConnectionDiagnostics.sanitizeMessage("MASQUE dependency unavailable timeout", "fallback"),
        )
    }

    @Test
    fun `connection diagnostics limit classification input and hide arbitrary Russian messages`() {
        val prefix = "я".repeat(2_048)
        val generic = "Не удалось выполнить операцию VPN. Подробности и причина ошибки доступны в журнале."

        assertEquals(generic, DesktopConnectionDiagnostics.sanitizeMessage(prefix + "MASQUE", "fallback"))
        assertEquals(
            "Не удалось запустить MASQUE. Подробности и причина ошибки доступны в журнале.",
            DesktopConnectionDiagnostics.sanitizeMessage("MASQUE" + prefix, "fallback"),
        )
    }

    @Test
    fun `connection diagnostics ignore cancellation failures`() {
        val store = DesktopLogStore(directory.resolve("desktop.log"), fixedClock())

        DesktopConnectionDiagnostics.recordFailure(
            store,
            "WARP",
            "Connect failed",
            kotlinx.coroutines.CancellationException("operation cancelled"),
        )

        assertTrue(store.readRecent().isEmpty())
        assertFalse(Files.exists(directory.resolve("desktop.log")))
    }

    @Test
    fun `append stores bounded sanitized events and clear removes log files`() {
        val logFile = directory.resolve("desktop.log")
        val store = DesktopLogStore(logFile, fixedClock())

        store.append(
            DesktopLogStore.Level.ERROR,
            "sing-box\nworker",
            "failed vless://alice:private-pass@proxy.invalid token=private-token " + "A".repeat(48),
        )

        val entry = store.readRecent().single()
        assertTrue(entry.startsWith("2026-11-30T07:00:00Z ERROR [sing-box worker]"))
        assertTrue(entry.contains("<redacted-uri>"))
        assertTrue(entry.contains("token=<redacted>"))
        assertFalse(entry.contains("private-pass"))
        assertFalse(entry.contains("private-token"))
        assertFalse(entry.contains("A".repeat(48)))

        store.clear()

        assertTrue(store.readRecent().isEmpty())
        assertFalse(Files.exists(logFile))
        assertFalse(Files.exists(directory.resolve("desktop.log.1")))
    }

    @Test
    fun `append redacts cookie client jwt bearer and jwt credentials`() {
        val emptyJson = "{               }"
        val encodedJson = Base64.getUrlEncoder().withoutPadding().encodeToString(emptyJson.toByteArray())
        val syntheticJwt = "$encodedJson.$encodedJson.fixture-signature"
        val logFile = directory.resolve("desktop.log")
        val store = DesktopLogStore(logFile, fixedClock())
        val secrets = listOf(
            "cookie-secret-value",
            "client-jwt-secret-value",
            "standalone-bearer-secret",
            "authorization-secret",
            syntheticJwt,
            "quoted-password-value",
            syntheticJwt,
        )
        store.append(
            DesktopLogStore.Level.ERROR,
            "WARP",
            "cookie=${secrets[0]} clientJwt=${secrets[1]} Bearer ${secrets[2]} " +
                "authorization=Bearer ${secrets[3]} " +
                "jwt=${secrets[4]} password=\"${secrets[5]} with spaces\" claim ${secrets[6]}",
        )

        val entry = store.readRecent().single()

        secrets.forEach { secret -> assertFalse(entry.contains(secret), "secret leaked: $secret") }
        assertTrue(entry.contains("cookie=<redacted>"))
        assertTrue(entry.contains("clientJwt=<redacted>"))
        assertTrue(entry.contains("Bearer <redacted>"))
        assertTrue(entry.contains("authorization=<redacted>"))
        assertTrue(entry.contains("jwt=<redacted>"))
        assertTrue(entry.contains("password=<redacted>"))
        assertTrue(entry.contains("claim <redacted-token>"))
    }

    @Test
    fun `FPTN diagnostic prefixes cannot expose adjacent credentials in any log path`() {
        val file = directory.resolve("desktop.log")
        val store = DesktopLogStore(file, fixedClock())
        val samples = listOf(
            "FPTN: login failed password=demo-pass",
            "FPTN: invalid token fptn:QUJD REVGR0hJ SktMTU5P UFFSU1RV",
            "FPTN: invalid token fptnb:QUJD REVGR0hJ SktMTU5P UFFSU1RV",
            "token=fptn:QUJD REVGR0hJ fptnb:QUJD REVGR0hJ SktMTU5P UFFSU1RV",
            "FPTN: request failed Authorization: Basic demo-basic",
            "FPTN:  request failed, token=demo-token; https://example.invalid/path",
            "FPTN: QUJD REVGR0hJ SktMTU5P UFFSU1RV password=demo-next",
            "token=fptnb: QUJD REVGR0hJ SktMTU5P UFFSU1RV; retry=3",
            "token=fptn:QUJD REVGR0hJ password=demo-pass",
            "Bearer fptn:QUJD REVGR0hJ SktMTU5P UFFSU1RV",
            "token=fptn:QUJD REVGR0hJ Bearer _demo_value",
            "Bearer fptn:QUJD REVGR0hJ Bearer -demo_suffix",
            "Bearer fptn:QUJD REVGR0hJ Bearer .demo_suffix",
            "Authorization: Bearer fptn:QUJD REVGR0hJ SktMTU5P UFFSU1RV password=demo-next",
            "FPTN: login failed password\u000b=\u000bdemo-pass",
            "fptnb:QUJDREVGR0hJSktMTU5PUFFSU1RV vless://secret@example.invalid:443",
            "token=fptn:QUJD REVGR0hJ SktMTU5P UFFSU1RV vless://secret@example.invalid:443",
        )
        val secrets = listOf(
            "demo-pass", "demo-basic", "demo-token", "demo-next", "QUJD", "REVGR0hJ", "SktMTU5P", "UFFSU1RV",
            "secret@",
            "_demo_value", "-demo_suffix", ".demo_suffix",
        )
        for (sample in samples) {
            val display = DesktopLogStore.sanitizeForDisplay(sample)
            val network = DesktopLogStore.sanitizeNetworkOutput(sample)
            store.append(DesktopLogStore.Level.ERROR, sample, sample)
            store.appendFailure("FPTN", sample, IllegalStateException(sample))
            store.appendCaughtFailure("FPTN", "failure", IOException(sample))
            listOf(display, network).forEach { output ->
                secrets.forEach { secret -> assertFalse(output.contains(secret)) }
            }
        }
        val disk = Files.readString(file)
        val visible = store.readRecent().joinToString("\n")
        secrets.forEach { secret ->
            assertFalse(disk.contains(secret))
            assertFalse(visible.contains(secret))
        }
        assertTrue(disk.contains("<redacted>"))
        assertTrue(disk.contains("<redacted-uri>"))

        val legacy = directory.resolve("legacy.log")
        Files.writeString(legacy, samples.joinToString("\n"))
        val sanitizedLegacy = DesktopLogStore(legacy, fixedClock()).readRecent().joinToString("\n")
        secrets.forEach { secret -> assertFalse(sanitizedLegacy.contains(secret)) }
    }

    @Test
    fun `append keeps opaque UUID shaped values redacted`() {
        val store = DesktopLogStore(directory.resolve("desktop.log"), fixedClock())
        val opaqueValue = "12345678-1234-1234-1234-123456789abc"

        store.append(DesktopLogStore.Level.ERROR, "Linux VPN", "opaque diagnostic value $opaqueValue")

        val entry = store.readRecent().single()
        assertFalse(entry.contains(opaqueValue))
        assertTrue(entry.contains("opaque diagnostic value <redacted-token>"))
    }

    @Test
    fun `append failure redacts compound credential names used by SDK errors`() {
        val store = DesktopLogStore(directory.resolve("desktop.log"), fixedClock())
        val values = listOf(
            "access-token-secret",
            "refresh-token-secret",
            "client-secret-value",
            "api-key-value",
            "id-token-secret",
        )

        DesktopConnectionDiagnostics.recordFailure(
            store,
            "URnetwork",
            "Native SDK failed",
            IllegalStateException(
                "access_token=${values[0]} refreshToken=${values[1]} client_secret=${values[2]} " +
                    "apiKey=${values[3]} id_token=${values[4]}",
            ),
        )

        val entries = store.readRecent()
        values.forEach { secret -> assertFalse(entries.joinToString("\n").contains(secret)) }
        assertTrue(entries.any { it.contains("access_token=<redacted>") })
        assertTrue(entries.any { it.contains("refreshToken=<redacted>") })
        assertTrue(entries.any { it.contains("client_secret=<redacted>") })
        assertTrue(entries.any { it.contains("apiKey=<redacted>") })
        assertTrue(entries.any { it.contains("id_token=<redacted>") })
    }

    @Test
    fun `append failure includes sanitized causes and stack frames`() {
        val store = DesktopLogStore(directory.resolve("desktop.log"), fixedClock())
        val root = IllegalArgumentException("token=private-token")
        val failure = IllegalStateException("startup failed", root).apply {
            addSuppressed(IOException("password=suppressed-secret"))
        }

        DesktopConnectionDiagnostics.recordFailure(store, "Linux VPN", "Connect failed", failure)

        val entries = store.readRecent()
        assertTrue(entries.any { it.contains("ERROR [Linux VPN] Connect failed") })
        assertTrue(entries.any { it.contains("failure: java.lang.IllegalStateException: startup failed") })
        assertTrue(entries.any { it.contains("caused by: java.lang.IllegalArgumentException: token=<redacted>") })
        assertTrue(entries.any { it.contains("suppressed: java.io.IOException: password=<redacted>") })
        assertTrue(entries.any { it.contains("at ru.ozero.desktop.settings.DesktopLogStoreTest") })
        assertFalse(entries.joinToString("\n").contains("private-token"))
        assertFalse(entries.joinToString("\n").contains("suppressed-secret"))
    }

    @Test
    fun `caught exceptions redact local paths credentials and remote addresses`() {
        val file = directory.resolve("desktop.log")
        val store = DesktopLogStore(file, fixedClock())
        val secrets = listOf(
            "/home/example/.config/ozero/private.json",
            "C:\\Users" + "\\example\\private.json",
            "private-token-value",
            "private.example",
            "192.0.2.10",
            "2001:db8::1",
        )
        val failure = IOException(
            "Read failed for ${secrets[0]} and ${secrets[1]} token=${secrets[2]} " +
                "server https://${secrets[3]}/path at ${secrets[4]} and [${secrets[5]}]:443",
        )

        store.appendCaughtFailure("Desktop", "Load profile", failure)

        val recorded = Files.readString(file)
        assertTrue(recorded.contains("Load profile: java.io.IOException: Read failed"))
        assertTrue(recorded.contains("https srv#"), recorded)
        assertTrue(recorded.contains("path#"))
        secrets.forEach { assertFalse(recorded.contains(it)) }
    }

    @Test
    fun `network output and exception records remove full credentialed URI before masking its fields`() {
        val file = directory.resolve("desktop.log")
        val store = DesktopLogStore(file, fixedClock())
        val source = "request https://user:pwd@logs.example.test/short-secret-endpoint?invite=abc&token=demo " +
            "next https://other:pass@other.example.test/private-route?password=sample"
        val secretParts = listOf(
            "user", "pwd", "logs.example.test", "short-secret-endpoint", "invite=abc", "demo",
            "other.example.test", "private-route", "sample", "pass@",
        )
        val network = DesktopLogStore.sanitizeNetworkOutput(source)
        store.appendCaughtFailure("test", "lookup", IOException(source))
        store.appendFailure("test", "lookup", IOException(source))
        val disk = Files.readString(file)
        val visible = store.readRecent().joinToString("\n")
        assertEquals(2, Regex("https srv#").findAll(network).count())
        for (output in listOf(network, disk, visible)) {
            assertTrue(Regex("https srv#").findAll(output).count() >= 2)
            secretParts.forEach { secret -> assertFalse(output.contains(secret)) }
        }
        val display = DesktopLogStore.sanitizeForDisplay(source)
        assertTrue(display.contains("https://<redacted>@logs.example.test"))
        assertFalse(display.contains("user:pwd"))
    }

    @Test
    fun `recent log tail only reads the previous rotation when necessary`() {
        val log = directory.resolve("desktop.log")
        val rotated = directory.resolve("desktop.log.1")
        Files.writeString(log, "now-1\nnow-2\n")
        val store = DesktopLogStore(log, fixedClock())
        Files.writeString(rotated, "old-1\nold-2\n")
        assertEquals(listOf("old-2", "now-1", "now-2"), store.readRecent(3))
        Files.write(rotated, byteArrayOf(0xff.toByte()))
        assertEquals(listOf("now-2"), store.readRecent(1))
    }

    @Test
    fun `interrupted rotation remains readable before a new current log is created`() {
        val log = directory.resolve("desktop.log")
        val rotated = log.resolveSibling("desktop.log.1")
        Files.writeString(rotated, "old-1\nold-2\n")
        val store = DesktopLogStore(log, fixedClock())

        assertEquals(listOf("old-2"), store.readRecent(limit = 1))
        store.append(DesktopLogStore.Level.INFO, "Desktop", "fresh")
        val recent = store.readRecent(limit = 2)
        assertEquals("old-2", recent.first())
        assertTrue(recent.last().endsWith("fresh"))
    }

    @Test
    fun `append rotates files at the size limit and keeps recent entries bounded`() {
        val logFile = directory.resolve("desktop.log")
        val store = DesktopLogStore(logFile, fixedClock())
        val rotationPayload = ("x".repeat(31) + " ").repeat(64)
        repeat(520) { index ->
            store.append(DesktopLogStore.Level.INFO, "desktop", "event-$index $rotationPayload")
        }

        val recent = store.readRecent()

        assertTrue(Files.exists(directory.resolve("desktop.log.1")))
        assertTrue(Files.size(logFile) <= DesktopLogStore.MAX_FILE_SIZE_BYTES)
        assertTrue(Files.size(directory.resolve("desktop.log.1")) <= DesktopLogStore.MAX_FILE_SIZE_BYTES)
        assertEquals(DesktopLogStore.MAX_RECENT_LINES, recent.size)
        assertTrue(recent.last().contains("event-519"))
    }

    @Test
    fun `clear rejects symbolic link paths`() {
        val target = directory.resolve("outside.log")
        Files.writeString(target, "keep")
        val linkedLog = directory.resolve("desktop.log")
        try {
            Files.createSymbolicLink(linkedLog, target.fileName)
        } catch (_: Exception) {
            assumeTrue(false, "Symbolic links are unavailable on this runner")
        }
        val store = DesktopLogStore(linkedLog, fixedClock())

        val failure = org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException::class.java) {
            store.clear()
        }

        assertEquals("Desktop log path is not a regular file", failure.message)
        assertEquals("keep", Files.readString(target))
    }

    private fun fixedClock(): Clock = Clock.fixed(Instant.parse("2026-11-30T07:00:00Z"), ZoneOffset.UTC)
}

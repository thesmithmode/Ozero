package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTimeout
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import ru.ozero.desktop.fixturePosixPath

class DesktopLogContactPrivacyTest {
    @TempDir
    lateinit var home: Path

    @Test
    fun `ordinary log events and exports omit synthetic contact identity`() {
        val contact = "fixture.contact+archive@example.invalid"
        val store = DesktopLogStore(home.resolve("desktop.log"))
        store.append(DesktopLogStore.Level.WARN, "Account", "Contact $contact refused.")
        val persisted = Files.readString(store.location())
        val display = store.readRecent().single()
        val legacy = "Contact $contact refused.\n"
        val exported = home.resolve("export.log")
        DesktopLogExport.write(exported, legacy)
        val finalCopy = DesktopLogExport.sanitize(legacy)
        val finalExport = Files.readString(exported)
        listOf(persisted, display, finalCopy, finalExport).forEach { text ->
            assertFalse("fixture.contact" in text)
            assertFalse(contact in text)
            assertTrue("Contact <redacted-email> refused." in text)
        }
    }

    @Test
    fun `exception and native output sanitizers erase local part before hashing the server domain`() {
        val contact = "fixture.contact+archive@example.invalid"
        val store = DesktopLogStore(home.resolve("desktop.log"))
        store.appendCaughtFailure("Account", "Read account", IOException("Invalid contact $contact"))
        val exception = Files.readString(store.location())
        val output = DesktopLogStore.sanitizeNetworkOutput("Rejected contact $contact")
        val ui = DesktopConnectionDiagnostics.sanitizeMessage("Ошибка для $contact", "fallback")
        listOf(exception, output).forEach { text ->
            assertFalse("fixture.contact" in text)
            assertFalse("+archive" in text)
            assertFalse(contact in text)
            assertTrue("<redacted-email>" in text)
        }
        assertEquals("Не удалось выполнить операцию VPN. Подробности и причина ошибки доступны в журнале.", ui)
    }

    @Test
    fun `connection diagnostics never show arbitrary Cyrillic details`() {
        val message = "Ошибка пользователя: ${fixturePosixPath("sandbox")} и secret.example.invalid"
        assertEquals(
            "Не удалось выполнить операцию VPN. Подробности и причина ошибки доступны в журнале.",
            DesktopConnectionDiagnostics.sanitizeMessage(message, "fallback"),
        )
        assertEquals(
            "Не удалось выполнить операцию VPN. Подробности и причина ошибки доступны в журнале.",
            DesktopConnectionDiagnostics.sanitizeMessage(null, message),
        )
        assertEquals("Ошибка сети", DesktopConnectionDiagnostics.sanitizeMessage("Ошибка сети", "fallback"))
    }

    @Test
    fun `long ordinary log text is sanitized promptly without losing a following contact`() {
        val ordinary = "x".repeat(32_768)
        val contact = "fixture.contact+archive@example.invalid"
        // A generous limit catches rescanning every starting character of a long non-email token.
        assertTimeout(Duration.ofSeconds(3)) {
            assertEquals("<redacted-token>", DesktopLogStore.sanitizeForDisplay(ordinary))
            assertEquals(
                "<redacted-token>; <redacted-email>",
                DesktopLogStore.sanitizeForDisplay("$ordinary; $contact"),
            )
        }
    }
}

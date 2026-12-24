package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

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
        listOf(persisted, display).forEach { text ->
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
        listOf(exception, output, ui).forEach { text ->
            assertFalse("fixture.contact" in text)
            assertFalse("+archive" in text)
            assertFalse(contact in text)
            assertTrue("<redacted-email>" in text)
        }
    }
}

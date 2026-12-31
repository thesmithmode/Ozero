package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopStrings

internal class DesktopFptnTokenPasteBoundaryTest : MainDesktopActionFixture() {
    @Test
    fun `ASCII token paste distinguishes valid length from oversize and keeps previous token`() {
        saveLocalFptnToken()
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "en")
            val original = checkNotNull(fptnTokenStore.load())
            val originalServer = selectedFptnServer
            val atLimit = "fptn:" + "!".repeat(MAX_FPTN_TOKEN_BYTES.toInt() - "fptn:".length)
            assertFalse(saveFptnTokenText(atLimit))
            assertEquals(DesktopStrings.get("desktop_engine_fptn_invalid", "en"), fptnImportError)
            assertEquals(original.rawToken, fptnTokenStore.load()?.rawToken)
            assertEquals(originalServer, selectedFptnServer)

            assertFalse(saveFptnTokenText(atLimit + "!"))
            assertEquals(DesktopStrings.get("desktop_engine_fptn_size", "en"), fptnImportError)
            assertEquals(original.rawToken, fptnTokenStore.load()?.rawToken)
            assertEquals(originalServer, selectedFptnServer)
            assertTrue(saveFptnTokenText(original.rawToken))
            assertEquals(original.rawToken, fptnTokenStore.load()?.rawToken)
            assertEquals(originalServer, selectedFptnServer)
            assertNull(fptnImportError)
        }
    }
}

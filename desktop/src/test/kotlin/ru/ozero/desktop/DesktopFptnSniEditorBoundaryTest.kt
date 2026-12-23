package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DEFAULT_FPTN_SNI_DOMAIN
import ru.ozero.desktop.settings.DesktopPaths

internal class DesktopFptnSniEditorBoundaryTest : MainDesktopActionFixture() {
    @Test
    fun `invalid drafts and failed writes retain the last saved SNI`() {
        with(desktop) {
            val original = userPreferences
            preferencesStore.save(original)
            updateFptnSniDraft("https://invalid.example:443")
            saveFptnSni()
            assertNotNull(fptnSniError)
            assertEquals(original, userPreferences)
            assertEquals(original.fptnSniDomain, fptnSni)

            updateFptnSniDraft("  edge.example  ")
            assertNull(fptnSniError)
            blockWrites(DesktopPaths.current.preferences()) {
                saveFptnSni()
                assertNotNull(fptnSniError)
                assertEquals(original, userPreferences)
                assertEquals(original.fptnSniDomain, fptnSni)
            }
            saveFptnSni()
            assertEquals("edge.example", fptnSni)
            assertEquals("edge.example", fptnSniDraft)
            assertEquals("edge.example", preferencesStore.load().fptnSniDomain)
            assertNull(fptnSniError)

            resetFptnSni()
            assertEquals(DEFAULT_FPTN_SNI_DOMAIN, fptnSni)
            assertEquals(DEFAULT_FPTN_SNI_DOMAIN, fptnSniDraft)
            assertEquals(DEFAULT_FPTN_SNI_DOMAIN, preferencesStore.load().fptnSniDomain)
        }
    }
}

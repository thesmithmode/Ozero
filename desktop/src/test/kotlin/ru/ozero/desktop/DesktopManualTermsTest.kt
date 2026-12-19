package ru.ozero.desktop

import java.awt.HeadlessException
import javax.swing.JOptionPane
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopPaths

internal class DesktopManualTermsTest : MainDesktopActionFixture() {
    @Test
    fun `automatic and unrelated connections never request consent and cancellation leaves it unset`() {
        with(desktop) {
            for (id in listOf(null, "WARP")) {
                assertTrue(confirmManualEngineTerms(id) { error("unexpected prompt") })
            }
            for (answer in listOf(JOptionPane.CANCEL_OPTION, JOptionPane.CLOSED_OPTION)) {
                assertFalse(confirmManualEngineTerms("URNETWORK") { answer })
                assertFalse(userPreferences.urNetworkTermsAccepted)
                assertFalse(preferencesStore.load().urNetworkTermsAccepted)
            }
            assertFalse(confirmManualEngineTerms("URNETWORK") { throw HeadlessException() })
            assertEquals("Не удалось показать условия URnetwork.", profileError)
            assertFalse(userPreferences.urNetworkTermsAccepted)
        }
    }

    @Test
    fun `consent is effective only after a successful save and is not requested twice`() {
        with(desktop) {
            blockWrites(DesktopPaths.current.preferences()) {
                assertFalse(confirmManualEngineTerms("URNETWORK") { JOptionPane.OK_OPTION })
                assertFalse(userPreferences.urNetworkTermsAccepted)
                assertEquals("Не удалось сохранить подтверждение условий URnetwork.", profileError)
            }
            assertTrue(confirmManualEngineTerms("URNETWORK") { JOptionPane.OK_OPTION })
            assertTrue(userPreferences.urNetworkTermsAccepted)
            assertTrue(preferencesStore.load().urNetworkTermsAccepted)
            assertTrue(confirmManualEngineTerms("URNETWORK") { error("duplicate prompt") })
        }
    }
}

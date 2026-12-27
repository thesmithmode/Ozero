package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class DesktopManualTermsTest : MainDesktopActionFixture() {
    @Test
    fun `manual URnetwork selection needs no extra confirmation`() {
        with(desktop) {
            assertTrue(selectManualEngine("URNETWORK") {})
            assertEquals("URNETWORK", userPreferences.manualEngineId)
        }
    }
}

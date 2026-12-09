package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DesktopFptnSniRestoreStateTest {
    @Test
    fun `restored editor displays persisted SNI as saved value and draft without stale error`() {
        val restoredPreferences = DesktopUserPreferences(fptnSniDomain = "restored.example")

        val editorState = DesktopFptnSniSettings.restoredEditorState(restoredPreferences)

        assertEquals("restored.example", editorState.saved)
        assertEquals("restored.example", editorState.draft)
        assertEquals(null, editorState.error)
    }
}

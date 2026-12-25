package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities

internal class DesktopPreferenceGenerationRegressionTest : MainDesktopActionFixture() {
    @Test
    fun `queued language change cannot overwrite a preference transaction or pending recovery`() {
        with(desktop) {
            SwingUtilities.invokeAndWait {
                val original = userPreferences.copy(languageTag = "ru")
                userPreferences = original
                preferencesStore.save(original)
                val bytes = checkNotNull(preferencesStore.snapshot())
                val reports = mutableListOf<String?>()
                val queued = {
                    savePreferenceChange(
                        userPreferences.copy(languageTag = "en"),
                        "Language update failed",
                        reports::add,
                    )
                }
                desktopBackupRestoring = true
                try {
                    assertFalse(queued())
                    assertEquals(original, userPreferences)
                    assertArrayEquals(bytes, preferencesStore.snapshot())
                } finally {
                    desktopBackupRestoring = false
                }
                desktopBackupRecoveryRequired = true
                try {
                    assertFalse(queued())
                    assertEquals(original, userPreferences)
                    assertArrayEquals(bytes, preferencesStore.snapshot())
                } finally {
                    desktopBackupRecoveryRequired = false
                }
                subscriptionCatalogCommitting = true
                try {
                    assertFalse(queued())
                    assertEquals(original, userPreferences)
                    assertArrayEquals(bytes, preferencesStore.snapshot())
                } finally {
                    subscriptionCatalogCommitting = false
                }
                assertTrue(reports.isEmpty())
                assertTrue(queued())
                assertEquals(original.copy(languageTag = "en"), preferencesStore.load())
                assertEquals(preferencesStore.load(), userPreferences)
                assertEquals(listOf<String?>(null), reports)
            }
        }
    }

    @Test
    fun `manual selection during pending recovery does not change persisted preference or request a switch`() {
        with(desktop) {
            val switches = AtomicInteger()
            SwingUtilities.invokeAndWait {
                userPreferences = userPreferences.copy(manualEngineId = "SINGBOX")
                preferencesStore.save(userPreferences)
                val original = userPreferences
                val bytes = checkNotNull(preferencesStore.snapshot())
                desktopBackupRecoveryRequired = true
                try {
                    assertFalse(selectManualEngine("FPTN", startSwitch = { switches.incrementAndGet() }))
                    assertEquals(original, userPreferences)
                    assertArrayEquals(bytes, preferencesStore.snapshot())
                    assertEquals(0, switches.get())
                } finally {
                    desktopBackupRecoveryRequired = false
                }
            }
        }
    }

    @Test
    fun `queued login preference cannot save while recovery owns the previous generation`() {
        with(desktop) {
            SwingUtilities.invokeAndWait {
                userPreferences = userPreferences.copy(autoConnect = true)
                preferencesStore.save(userPreferences)
                val original = userPreferences
                val bytes = checkNotNull(preferencesStore.snapshot())
                desktopBackupRecoveryRequired = true
                try {
                    updateAutoStartPreference(false)
                    assertEquals(original, userPreferences)
                    assertArrayEquals(bytes, preferencesStore.snapshot())
                    assertEquals(null, autoStartError)
                } finally {
                    desktopBackupRecoveryRequired = false
                }
            }
        }
    }

    @Test
    fun `queued FPTN form save or reset cannot replace an owned preference generation`() {
        with(desktop) {
            SwingUtilities.invokeAndWait {
                val original = userPreferences.copy(fptnSniDomain = "saved.example")
                userPreferences = original
                preferencesStore.save(original)
                fptnSni = "saved.example"
                fptnSniDraft = "replacement.example"
                fptnSniError = null
                val bytes = checkNotNull(preferencesStore.snapshot())
                val queuedSave = saveFptnSni
                val queuedReset = resetFptnSni
                val flags = listOf<(Boolean) -> Unit>(
                    { desktopBackupRestoring = it },
                    { desktopBackupRecoveryRequired = it },
                    { subscriptionCatalogCommitting = it },
                )
                flags.forEach { blocking ->
                    blocking(true)
                    try {
                        listOf(queuedSave, queuedReset).forEach { queued ->
                            queued()
                            assertEquals(original, userPreferences)
                            assertArrayEquals(bytes, preferencesStore.snapshot())
                            assertEquals("saved.example", fptnSni)
                            assertEquals("replacement.example", fptnSniDraft)
                            assertEquals(null, fptnSniError)
                        }
                    } finally {
                        blocking(false)
                    }
                }
                queuedSave()
                assertEquals(original.copy(fptnSniDomain = "replacement.example"), preferencesStore.load())
                assertEquals("replacement.example", fptnSni)
                assertEquals(fptnSni, fptnSniDraft)
            }
        }
    }
}

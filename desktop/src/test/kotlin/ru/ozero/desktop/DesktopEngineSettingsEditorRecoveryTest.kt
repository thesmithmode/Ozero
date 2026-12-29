package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.settings.DEFAULT_FPTN_SNI_DOMAIN
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopStrings

internal class DesktopEngineSettingsEditorRecoveryTest : MainDesktopActionFixture() {
    @Test
    fun `SNI validation and save errors follow language without changing saved preferences`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val savedDomain = userPreferences.fptnSniDomain
            updateFptnSni("bad domain")
            DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).forEach { tag ->
                userPreferences = userPreferences.copy(languageTag = tag)
                assertEquals(DesktopStrings.get("desktop_engine_fptn_sni_invalid", tag), fptnSniError)
                assertEquals(savedDomain, userPreferences.fptnSniDomain)
            }
            blockWrites(DesktopPaths.current.preferences()) {
                updateFptnSni("valid.example")
                DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).forEach { tag ->
                    userPreferences = userPreferences.copy(languageTag = tag)
                    assertEquals(DesktopStrings.get("desktop_engine_fptn_sni_save", tag), fptnSniError)
                    assertEquals(savedDomain, userPreferences.fptnSniDomain)
                }
            }
            userPreferences = userPreferences.copy(languageTag = "ru")
            assertEquals("Не удалось сохранить домен SNI. Предыдущее значение сохранено.", fptnSniError)
        }
    }

    @Test
    fun `invalid and unsaved SNI drafts leave the last saved value intact`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            updateFptnSni(" first.example ")
            val saved = userPreferences
            assertEquals("first.example", fptnSni)
            updateFptnSniDraft("bad domain")
            saveFptnSni()
            assertEquals("Укажите корректный домен SNI.", fptnSniError)
            assertEquals("bad domain", fptnSniDraft)
            assertEquals(saved, preferencesStore.load())

            updateFptnSniDraft("next.example")
            assertNull(fptnSniError)
            blockWrites(DesktopPaths.current.preferences()) {
                saveFptnSni()
                assertEquals(saved, userPreferences)
                assertEquals("first.example", fptnSni)
                assertEquals("next.example", fptnSniDraft)
                assertEquals("Не удалось сохранить домен SNI. Предыдущее значение сохранено.", fptnSniError)
            }
            saveFptnSni()
            assertEquals("next.example", preferencesStore.load().fptnSniDomain)
            assertNull(fptnSniError)
            resetFptnSni()
            assertEquals(DEFAULT_FPTN_SNI_DOMAIN, fptnSniDraft)
            assertEquals(DEFAULT_FPTN_SNI_DOMAIN, preferencesStore.load().fptnSniDomain)
        }
    }

    @Test
    fun `failed MASQUE priority changes preserve preferences and can be retried`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val original = userPreferences
            blockWrites(DesktopPaths.current.preferences()) {
                setMasqueAutoEnabled(true)
                assertEquals(original, userPreferences)
                assertEquals("Не удалось сохранить Auto-приоритет MASQUE.", masqueError)
            }
            setMasqueAutoEnabled(true)
            val enabled = preferencesStore.load()
            assertEquals(1, enabled.engineAutoPriority.count { it == "MASQUE" })
            setMasqueAutoEnabled(true)
            assertEquals(enabled, preferencesStore.load())
            assertNull(masqueError)
            blockWrites(DesktopPaths.current.preferences()) {
                setMasqueAutoEnabled(false)
                assertEquals(enabled, userPreferences)
            }
            setMasqueAutoEnabled(false)
            assertEquals(false, preferencesStore.load().engineAutoPriority.contains("MASQUE"))
            assertNull(masqueError)
        }
    }

    @Test
    fun `transport changes are ignored during registration and failures preserve the previous setting`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val original = masqueSettings
            masqueBusy = true
            saveMasqueTransport(MasqueTransport.H2)
            assertEquals(original, masqueSettings)
            masqueBusy = false
            blockWrites(DesktopPaths.current.masqueProfile()) {
                saveMasqueTransport(MasqueTransport.H2)
                assertEquals(original, masqueSettings)
                assertEquals("Не удалось сохранить транспорт MASQUE.", masqueError)
            }
            saveMasqueTransport(MasqueTransport.H2)
            assertEquals(MasqueTransport.H2, masqueProfileStore.load().transport)
            assertNull(masqueError)
        }
    }
}

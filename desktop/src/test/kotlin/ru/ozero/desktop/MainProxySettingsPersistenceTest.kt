package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.settings.DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY
import ru.ozero.desktop.settings.DesktopMasterDnsConfig
import ru.ozero.desktop.settings.DesktopPaths

internal class MainProxySettingsPersistenceTest : MainDesktopActionFixture() {
    @ParameterizedTest
    @ValueSource(strings = ["MASQUE", "MASTERDNS"])
    fun `priority changes preserve the last order on failure and recover an empty order`(engine: String) {
        with(desktop) {
            fun toggle(enabled: Boolean) {
                if (engine == "MASQUE") setMasqueAutoEnabled(enabled) else setMasterDnsAutoEnabled(enabled)
            }
            fun error() = if (engine == "MASQUE") masqueError else masterDnsError
            val initial = userPreferences.copy(engineAutoPriority = listOf("FPTN"))
            preferencesStore.save(initial)
            userPreferences = initial
            toggle(true)
            toggle(true)
            val added = listOf("FPTN", engine)
            assertEquals(added, preferencesStore.load().engineAutoPriority)
            blockWrites(DesktopPaths.current.preferences()) {
                toggle(false)
                assertEquals(added, userPreferences.engineAutoPriority)
                assertTrue(error() != null)
            }
            assertEquals(added, preferencesStore.load().engineAutoPriority)
            toggle(false)
            assertNull(error())
            assertEquals(listOf("FPTN"), preferencesStore.load().engineAutoPriority)
            val last = userPreferences.copy(engineAutoPriority = listOf(engine))
            preferencesStore.save(last)
            userPreferences = last
            toggle(false)
            assertEquals(DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY, preferencesStore.load().engineAutoPriority)
        }
    }

    @Test
    fun `MASQUE clear failure keeps the registered profile until a successful retry`() {
        val profile = saveLocalMasqueProfile()
        with(desktop) {
            val original = masqueSettings
            blockWrites(DesktopPaths.current.masqueProfile()) {
                clearMasqueProfile()
                awaitUi { !masqueBusy }
                assertEquals("Не удалось удалить MASQUE-профиль.", masqueError)
                assertEquals(original, masqueSettings)
            }
            assertEquals(profile.exportJson(), masqueProfileStore.load().profile?.exportJson())
            clearMasqueProfile()
            awaitUi { !masqueBusy }
            assertNull(masqueSettings.profile)
            assertNull(masqueProfileStore.load().profile)
            assertEquals(MasqueTransport.H2, masqueProfileStore.load().transport)
        }
    }

    @Test
    fun `MASQUE transport is committed only after the profile store accepts it`() {
        saveLocalMasqueProfile()
        with(desktop) {
            val original = masqueSettings
            blockWrites(DesktopPaths.current.masqueProfile()) {
                saveMasqueTransport(MasqueTransport.H3)
                assertEquals("Не удалось сохранить транспорт MASQUE.", masqueError)
                assertEquals(original, masqueSettings)
            }
            assertEquals(original.transport, masqueProfileStore.load().transport)
            saveMasqueTransport(MasqueTransport.H3)
            assertNull(masqueError)
            assertEquals(MasqueTransport.H3, masqueSettings.transport)
            assertEquals(MasqueTransport.H3, masqueProfileStore.load().transport)
            assertEquals(original.profile?.exportJson(), masqueProfileStore.load().profile?.exportJson())
        }
    }

    @Test
    fun `MasterDNS rejects invalid resolvers and retains saved data after a write failure`() {
        with(desktop) {
            val original = DesktopMasterDnsConfig("[old]", listOf("192.0.2.1"))
            masterDnsConfigStore.save(original)
            masterDnsConfig = original
            saveMasterDnsConfig("[new]", listOf("not a resolver"))
            assertTrue(masterDnsError != null)
            assertEquals(original, masterDnsConfig)
            assertEquals(original, masterDnsConfigStore.load())
            blockWrites(DesktopPaths.current.masterDns()) {
                saveMasterDnsConfig("[new]", listOf("192.0.2.2"))
                assertTrue(masterDnsError != null)
                assertEquals(original, masterDnsConfig)
            }
            saveMasterDnsConfig("[new]", listOf("192.0.2.2"))
            assertNull(masterDnsError)
            assertEquals(DesktopMasterDnsConfig("[new]", listOf("192.0.2.2")), masterDnsConfigStore.load())
        }
    }
}

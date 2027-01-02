package ru.ozero.app.settings

import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginescore.settings.SettingsModel
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsRepositoryAutoPriorityTest : SettingsRepositoryFixture() {
    @Test
    fun `priority containing only disallowed engines falls back without enabling Opera`() = runTest {
        repository.setEngineAutoPriority(listOf(EngineId.OPERA, EngineId.OPERA))
        assertNull(dataStore.data.first()[SettingsKeys.ENGINE_AUTO_PRIORITY])
        assertEquals(SettingsModel.DEFAULT_ENGINE_AUTO_PRIORITY, repository.settings.first().engineAutoPriority)
        dataStore.edit { it[SettingsKeys.ENGINE_AUTO_PRIORITY] = " TGWSS,OPERA,TGWSS " }
        assertEquals(SettingsModel.DEFAULT_ENGINE_AUTO_PRIORITY, repository.settings.first().engineAutoPriority)
    }

    @Test
    fun `Opera automatic routing requires explicit consent even for legacy priorities`() = runTest {
        assertFalse(EngineId.OPERA in repository.settings.first().engineAutoPriority)
        dataStore.edit { it[SettingsKeys.ENGINE_AUTO_PRIORITY] = "OPERA,WARP" }
        assertFalse(EngineId.OPERA in repository.settings.first().engineAutoPriority)
        repository.setEngineAutoPriority(listOf(EngineId.OPERA, EngineId.WARP))
        assertFalse(EngineId.OPERA in repository.settings.first().engineAutoPriority)
        repository.setOperaAutoEnabled(true)
        assertEquals(EngineId.OPERA, repository.settings.first().engineAutoPriority.last())
        repository.setEngineAutoPriority(listOf(EngineId.OPERA, EngineId.WARP))
        assertEquals(EngineId.OPERA, repository.settings.first().engineAutoPriority.first())
        repository.setOperaAutoEnabled(true)
        assertEquals(EngineId.OPERA, repository.settings.first().engineAutoPriority.first())
        repository.setOperaAutoEnabled(false)
        assertFalse(EngineId.OPERA in repository.settings.first().engineAutoPriority)
        assertEquals(false, dataStore.data.first()[SettingsKeys.OPERA_AUTO_ENABLED])
        repository.setManualEngine(EngineId.OPERA)
        assertEquals(EngineId.OPERA, repository.settings.first().manualEngine)
    }

    @Test
    fun `engineAutoPriority defaults include gfVPN and exclude opt in and Telegram engines`() = runTest {
        val current = repository.settings.first()
        assertEquals(
            listOf(
                EngineId.WARP, EngineId.URNETWORK, EngineId.BYEDPI,
                EngineId.SINGBOX, EngineId.FPTN,
                EngineId.MASQUE, EngineId.GFVPN,
            ),
            current.engineAutoPriority,
        )
    }

    @Test
    fun `setEngineAutoPriority сохраняет CSV и читается обратно с reconcile`() = runTest {
        repository.setEngineAutoPriority(listOf(EngineId.WARP, EngineId.URNETWORK, EngineId.BYEDPI))
        assertEquals(
            listOf(
                EngineId.WARP, EngineId.URNETWORK, EngineId.BYEDPI,
                EngineId.SINGBOX, EngineId.FPTN,
                EngineId.MASQUE, EngineId.GFVPN,
            ),
            repository.settings.first().engineAutoPriority,
        )
    }

    @Test
    fun `setEngineAutoPriority дедуплицирует и reconcile добавляет недостающие`() = runTest {
        repository.setEngineAutoPriority(
            listOf(
                EngineId.BYEDPI, EngineId.FPTN, EngineId.BYEDPI, EngineId.WARP,
            ),
        )
        assertEquals(
            listOf(
                EngineId.BYEDPI, EngineId.FPTN, EngineId.WARP,
                EngineId.URNETWORK, EngineId.SINGBOX,
                EngineId.MASQUE, EngineId.GFVPN,
            ),
            repository.settings.first().engineAutoPriority,
        )
    }

    @Test
    fun `setEngineAutoPriority с пустым списком возвращает default`() = runTest {
        repository.setEngineAutoPriority(emptyList())
        assertEquals(
            SettingsModel.DEFAULT_ENGINE_AUTO_PRIORITY,
            repository.settings.first().engineAutoPriority,
        )
    }

    @Test
    fun `engineAutoPriority с unknown id в CSV падает на default`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.ENGINE_AUTO_PRIORITY] = "ROGUE,NOPE"
        }
        assertEquals(
            SettingsModel.DEFAULT_ENGINE_AUTO_PRIORITY,
            repository.settings.first().engineAutoPriority,
        )
    }

    @Test
    fun `enabled Opera remains available when stored priority is absent or unusable`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.OPERA_AUTO_ENABLED] = true
            prefs.remove(SettingsKeys.ENGINE_AUTO_PRIORITY)
        }
        val defaults = SettingsModel.DEFAULT_ENGINE_AUTO_PRIORITY + EngineId.OPERA
        assertEquals(defaults, repository.settings.first().engineAutoPriority)

        dataStore.edit { prefs -> prefs[SettingsKeys.ENGINE_AUTO_PRIORITY] = "unknown,TGWSS" }
        assertEquals(defaults, repository.settings.first().engineAutoPriority)

        dataStore.edit { prefs -> prefs[SettingsKeys.ENGINE_AUTO_PRIORITY] = "WARP,unknown,WARP,BYEDPI" }
        val priority = repository.settings.first().engineAutoPriority
        assertEquals(listOf(EngineId.WARP, EngineId.BYEDPI), priority.take(2))
        assertTrue(EngineId.OPERA in priority)
        assertFalse(priority.any { it.name == "TGWSS" })
        assertEquals(priority.size, priority.distinct().size)
    }

    @Test
    fun `engineAutoPriority CSV с trim spaces и reconcile`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.ENGINE_AUTO_PRIORITY] = " WARP , BYEDPI "
        }
        assertEquals(
            listOf(
                EngineId.WARP, EngineId.BYEDPI, EngineId.URNETWORK,
                EngineId.SINGBOX, EngineId.FPTN,
                EngineId.MASQUE, EngineId.GFVPN,
            ),
            repository.settings.first().engineAutoPriority,
        )
    }

    @Test
    fun guardedMoveRecognizesDefaultPriorityAndRejectsAnAlreadySupersededTap() = runTest {
        val before = repository.settings.first().engineAutoPriority
        val after = listOf(before[1], before[0]) + before.drop(2)
        assertNull(dataStore.data.first()[SettingsKeys.ENGINE_AUTO_PRIORITY])
        assertTrue(repository.setEngineAutoPriorityIfCurrent(before, after))
        assertEquals(after, repository.settings.first().engineAutoPriority)
        val committed = dataStore.data.first()
        assertFalse(repository.setEngineAutoPriorityIfCurrent(before, after))
        assertEquals(committed, dataStore.data.first())
        assertNull(committed[SettingsKeys.OPERA_AUTO_ENABLED])
    }

    @Test
    fun guardedMoveUsesLegacyEffectiveOrderAndPreservesTheCurrentOperaConsent() = runTest {
        dataStore.edit {
            it[SettingsKeys.OPERA_AUTO_ENABLED] = true
            it[SettingsKeys.IPV6_ENABLED] = false
            it[SettingsKeys.ENGINE_AUTO_PRIORITY] = " WARP,TGWSS,OPERA,BYEDPI "
        }
        val enabled = repository.settings.first().engineAutoPriority
        val moved = listOf(enabled[1], enabled[0]) + enabled.drop(2)
        assertTrue(EngineId.OPERA in enabled)
        assertTrue(repository.setEngineAutoPriorityIfCurrent(enabled, moved))
        assertEquals(moved, repository.settings.first().engineAutoPriority)
        assertEquals(true, dataStore.data.first()[SettingsKeys.OPERA_AUTO_ENABLED])
        repository.setOperaAutoEnabled(false)
        val disabled = repository.settings.first().engineAutoPriority
        val committed = dataStore.data.first()
        assertFalse(repository.setEngineAutoPriorityIfCurrent(moved, enabled))
        assertEquals(committed, dataStore.data.first())

        val after = listOf(disabled[1], disabled[0]) + disabled.drop(2)
        assertTrue(repository.setEngineAutoPriorityIfCurrent(disabled, after))
        assertEquals(after, repository.settings.first().engineAutoPriority)
        val prefs = dataStore.data.first()
        assertEquals(false, prefs[SettingsKeys.OPERA_AUTO_ENABLED])
        assertEquals(false, prefs[SettingsKeys.IPV6_ENABLED])
        assertFalse(EngineId.OPERA in after)
    }
}

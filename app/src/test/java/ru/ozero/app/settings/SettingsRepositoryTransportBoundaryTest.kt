package ru.ozero.app.settings

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsKeys
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SettingsRepositoryTransportBoundaryTest : SettingsRepositoryFixture() {
    @Test
    fun `manual MASQUE initializes transport and invalid transport cannot change settings`() = runTest {
        repository.setManualEngine(EngineId.MASQUE)
        val before = dataStore.data.first()
        assertEquals(EngineId.MASQUE.name, before[SettingsKeys.MANUAL_ENGINE])
        assertEquals(EngineId.MASQUE.name, before[SettingsKeys.WARP_TRANSPORT])
        assertEquals(EngineId.MASQUE, repository.settings.first().warpTransport)

        EngineId.entries.filterNot { it == EngineId.WARP || it == EngineId.MASQUE }.forEach { invalid ->
            assertFailsWith<IllegalArgumentException> { repository.setWarpTransport(invalid) }
            assertEquals(before, dataStore.data.first())
        }
    }
}

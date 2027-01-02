package ru.ozero.app.ui.settings.engines

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.app.R
import ru.ozero.enginewarp.ImportedWarpConfig
import java.io.ByteArrayInputStream
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class WarpEngineSettingsImportTest : WarpEngineSettingsTestFixtures() {

    @Test
    fun `available picker clears only its own unavailable error`() = runTest {
        vm.onImportPickerLaunch(false)
        assertEquals(R.string.warp_import_error, vm.uiState.value.errorMessageRes)
        vm.onImportPickerLaunch(true)
        assertNull(vm.uiState.value.errorMessageRes)
        vm.onImportOpenFailed(IOException("revoked"))
        vm.onImportPickerLaunch(true)
        assertEquals("revoked", vm.uiState.value.errorMessage)
        assertEquals(0, store.slotCount())

        importer.setConfig(sampleConfig)
        vm.onImportFile({ ByteArrayInputStream(ByteArray(0)) })
        vm.uiState.first { it.importSuccessCount == 1 }
        vm.onImportFile({ ByteArrayInputStream(ByteArray(0)) })
        vm.uiState.first { it.errorMessageRes == R.string.warp_duplicate_hint }
        vm.onImportPickerLaunch(true)
        assertEquals(R.string.warp_duplicate_hint, vm.uiState.value.errorMessageRes)
        assertEquals(1, store.slotCount())
    }

    @Test
    fun `activating another slot preserves the unrelated duplicate import hint`() = runTest {
        val first = store.addSlot("First", sampleConfig)
        val second = store.addSlot("Second", sampleConfig.copy(privateKey = "second-private-key"))
        vm.uiState.first { it.activeSlotId == first && it.slots.size == 2 }
        importer.setConfig(sampleConfig)
        vm.onImportFile({ ByteArrayInputStream(ByteArray(0)) })
        vm.uiState.first { it.errorMessageRes == R.string.warp_duplicate_hint }

        vm.onSetActive(second)
        vm.uiState.first { it.activeSlotId == second }
        advanceUntilIdle()
        assertEquals(second, store.setActiveCalls.single())
        assertEquals(second, store.activeSlot().first()?.id)
        assertEquals(R.string.warp_duplicate_hint, vm.uiState.value.errorMessageRes)
        assertNull(vm.uiState.value.errorMessage)
        assertEquals(2, store.slotCount())
    }

    @Test
    fun `unreadable document leaves the current catalog intact and another selection can succeed`() = runTest {
        vm.onImportFile({ null })
        vm.uiState.first { it.errorMessage == "Файл недоступен" }
        vm.onImportFile({ throw SecurityException("revoked") })
        vm.uiState.first { it.errorMessage == "revoked" }
        assertEquals(0, store.slotCount())
        importer.setConfig(sampleConfig)
        vm.onImportFile({ ByteArrayInputStream(byteArrayOf(1)) }, "Recovered")
        vm.uiState.first { it.importSuccessCount == 1 }
        assertEquals("Recovered", vm.uiState.value.slots.single().name)
    }

    @Test
    fun `onImportFile success добавляет слот и увеличивает importSuccessCount`() = runTest {
        importer.setConfig(sampleConfig)
        vm.onImportFile({ ByteArrayInputStream(ByteArray(0)) })
        vm.uiState.first { it.importSuccessCount == 1 }
        assertEquals(1, store.slotCount())
        assertNull(vm.uiState.value.errorMessage)
        assertEquals(1, vm.uiState.value.importSuccessCount)
    }

    @Test
    fun `onImportFile success uses exact display name`() = runTest {
        importer.setConfig(sampleConfig)
        vm.onImportFile({ ByteArrayInputStream(ByteArray(0)) }, "WARPv2_83.conf")
        vm.uiState.first { it.importSuccessCount == 1 }
        assertEquals("WARPv2_83.conf", vm.uiState.value.slots.first().name)
    }

    @Test
    fun `onImportFile blank display name falls back to generated slot names`() = runTest {
        importer.setConfig(sampleConfig)
        vm.onImportFile({ ByteArrayInputStream(ByteArray(0)) }, " ")
        vm.uiState.first { it.importSuccessCount == 1 }
        importer.setConfig(sampleConfig.copy(privateKey = "second-private-key"))
        vm.onImportFile({ ByteArrayInputStream(ByteArray(0)) }, null)
        vm.uiState.first { it.importSuccessCount == 2 }
        val names = vm.uiState.value.slots.map { it.name }.sorted()
        assertEquals(listOf("Ozero-1", "Ozero-2"), names)
    }

    @Test
    fun `onImportFile failure ставит errorMessage и не добавляет слот`() = runTest {
        importer.result = Result.failure<ImportedWarpConfig>(IOException("bad file"))
        vm.onImportFile({ ByteArrayInputStream(ByteArray(0)) })
        vm.uiState.first { it.errorMessage == "bad file" }
        assertEquals("bad file", vm.uiState.value.errorMessage)
        assertEquals(0, store.slotCount())
    }

    @Test
    fun `onImportFile failure без message — fallback import failed`() = runTest {
        importer.result = Result.failure<ImportedWarpConfig>(RuntimeException())
        vm.onImportFile({ ByteArrayInputStream(ByteArray(0)) })
        vm.uiState.first { it.errorMessage == "import failed" }
        assertEquals("import failed", vm.uiState.value.errorMessage)
    }

    @Test
    fun `onImportFile успешный дважды разными конфигами — importSuccessCount равен двум`() = runTest {
        importer.setConfig(sampleConfig)
        vm.onImportFile({ ByteArrayInputStream(ByteArray(0)) })
        vm.uiState.first { it.importSuccessCount == 1 }
        importer.setConfig(sampleConfig.copy(privateKey = "second-private-key"))
        vm.onImportFile({ ByteArrayInputStream(ByteArray(0)) })
        vm.uiState.first { it.importSuccessCount == 2 }
        assertEquals(2, vm.uiState.value.importSuccessCount)
    }

    @Test
    fun `onImportFile дубликата возвращает errorMessageRes warp_duplicate_hint`() = runTest {
        importer.setConfig(sampleConfig)
        vm.onImportFile({ ByteArrayInputStream(ByteArray(0)) })
        vm.uiState.first { it.importSuccessCount == 1 }
        vm.onImportFile({ ByteArrayInputStream(ByteArray(0)) })
        vm.uiState.first { it.errorMessageRes == R.string.warp_duplicate_hint }
        assertEquals(1, store.slotCount(), "дубликат не должен добавляться")
        assertEquals(1, vm.uiState.value.importSuccessCount)
        assertEquals(R.string.warp_duplicate_hint, vm.uiState.value.errorMessageRes)
        assertNull(vm.uiState.value.errorMessage)
    }
}

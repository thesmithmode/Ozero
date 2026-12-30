package ru.ozero.app.ui.settings.engines

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginewarp.RegisteredWarpConfig
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WarpEngineSettingsRegistrationTest : WarpEngineSettingsTestFixtures() {

    @Test
    fun `onGenerate success добавляет ровно один слот`() = runTest {
        auto.setConfig(sampleConfig)
        vm.onGenerate()
        advanceUntilIdle()
        assertEquals(1, store.slotCount())
    }

    @Test
    fun `onGenerate failure ставит errorMessageRes-hint и не добавляет слот`() = runTest {
        auto.result = Result.failure<RegisteredWarpConfig>(IllegalStateException("network down"))
        vm.onGenerate()
        advanceUntilIdle()
        val s = vm.uiState.value
        assertFalse(s.isRegistering)
        assertNull(s.errorMessage)
        assertEquals(ru.ozero.app.R.string.warp_register_error_hint, s.errorMessageRes)
        assertEquals(0, store.slotCount())
    }

    @Test
    fun `onGenerate failure без message — тоже errorMessageRes-hint`() = runTest {
        auto.result = Result.failure<RegisteredWarpConfig>(RuntimeException())
        vm.onGenerate()
        advanceUntilIdle()
        assertNull(vm.uiState.value.errorMessage)
        assertEquals(ru.ozero.app.R.string.warp_register_error_hint, vm.uiState.value.errorMessageRes)
    }

    @Test
    fun `onGenerate во время isRegistering=true игнорируется`() = runTest {
        auto.setConfig(sampleConfig)
        auto.callCount = 0
        vm.onGenerate()
        vm.onGenerate()
        vm.onGenerate()
        advanceUntilIdle()
        assertEquals(1, auto.callCount, "Параллельный onGenerate обязан игнорировать дубли")
    }

    @Test
    fun `onGenerate ставит isRegistering=true до завершения`() = runTest {
        var observed = false
        auto.beforeReturn = {
            observed = vm.uiState.value.isRegistering
        }
        auto.setConfig(sampleConfig)
        vm.onGenerate()
        advanceUntilIdle()
        assertTrue(observed, "isRegistering обязан быть true пока auto.register выполняется")
    }

    @Test
    fun `onCancelGenerate отменяет register и сбрасывает isRegistering`() = runTest {
        auto.delayMs = 60_000L
        auto.setConfig(sampleConfig)
        vm.onGenerate()
        runCurrent()
        assertTrue(vm.uiState.value.isRegistering)
        vm.onCancelGenerate()
        runCurrent()
        assertFalse(vm.uiState.value.isRegistering)
        advanceTimeBy(120_000L)
        advanceUntilIdle()
        assertEquals(0, store.slotCount(), "cancel прерывает register — слот не добавляется")
    }

    @Test
    fun `onGenerate сбрасывает progressMirror после успеха`() = runTest {
        auto.setConfig(sampleConfig)
        auto.progressToEmit = "3/78"
        vm.onGenerate()
        advanceUntilIdle()
        assertNull(vm.uiState.value.progressMirror, "progressMirror сбрасывается после успеха")
    }
}

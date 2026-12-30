package ru.ozero.app.ui.settings.engines

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.ByeDpiArgs
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.EngineConfig
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ByeDpiEngineSettingsViewModelTest : ByeDpiEngineSettingsViewModelFixture() {
    @Test
    fun `после init Content имеет default args если savedArgs null`() = runTest(dispatcher) {
        advanceUntilIdle()
        val state = vm.uiState.value
        assertIs<ByeDpiSettingsUiState.Content>(state)
        assertEquals(EngineConfig.ByeDpi().args, state.args)
        assertNull(state.savedArgs)
        assertTrue(state.usingDefault)
    }

    @Test
    fun `Content показывает savedArgs если есть`() = runTest(dispatcher) {
        repo.emit(SettingsModel.DEFAULT.copy(byedpiWinningArgs = "-Ku -An"))
        advanceUntilIdle()
        val state = vm.uiState.value as ByeDpiSettingsUiState.Content
        assertEquals("-Ku -An", state.args)
        assertEquals("-Ku -An", state.savedArgs)
    }

    @Test
    fun `onArgsChange меняет args, dirty=true`() = runTest(dispatcher) {
        advanceUntilIdle()
        vm.onArgsChange("-Ku -An -d4")
        val state = vm.uiState.value as ByeDpiSettingsUiState.Content
        assertEquals("-Ku -An -d4", state.args)
        assertTrue(state.dirty)
    }

    @Test
    fun `onSave с custom args сохраняет в repository`() = runTest(dispatcher) {
        advanceUntilIdle()
        vm.onArgsChange("-Ku -An -d4")
        vm.onSave()
        advanceUntilIdle()
        assertEquals(listOf<String?>("-Ku -An -d4"), repo.byedpiUpdates)
    }

    @Test
    fun `onArgsChange ignores text over max length`() = runTest(dispatcher) {
        advanceUntilIdle()
        val initial = (vm.uiState.value as ByeDpiSettingsUiState.Content).args

        vm.onArgsChange("x".repeat(ByeDpiArgs.MAX_LENGTH + 1))

        val state = vm.uiState.value as ByeDpiSettingsUiState.Content
        assertEquals(initial, state.args)
    }

    @Test
    fun clearingCustomArgumentsRestoresAcceptedDefaults() = runTest(dispatcher) {
        repo.emit(SettingsModel.DEFAULT.copy(byedpiWinningArgs = "-K"))
        advanceUntilIdle()
        vm.onArgsChange("   ")
        vm.onSave()
        advanceUntilIdle()

        assertEquals(listOf<String?>(null), repo.byedpiUpdates)
        assertEquals(listOf(true), repo.defaultAcceptedUpdates)
    }

    @Test
    fun `onSave does not persist args over token limit`() = runTest(dispatcher) {
        advanceUntilIdle()
        vm.onArgsChange((1..ByeDpiArgs.MAX_TOKENS + 1).joinToString(" ") { "-x" })

        vm.onSave()
        advanceUntilIdle()

        assertEquals(listOf<String?>(null), repo.byedpiUpdates)
    }

    @Test
    fun `onSave с default args записывает null (clear override)`() = runTest(dispatcher) {
        advanceUntilIdle()
        vm.onArgsChange(EngineConfig.ByeDpi().args)
        vm.onSave()
        advanceUntilIdle()
        assertEquals(listOf<String?>(null), repo.byedpiUpdates)
    }

    @Test
    fun `onSave с default args выставляет defaultAccepted=true в repo`() = runTest(dispatcher) {
        advanceUntilIdle()
        vm.onArgsChange(EngineConfig.ByeDpi().args)
        vm.onSave()
        advanceUntilIdle()
        assertEquals(listOf(true), repo.defaultAcceptedUpdates)
    }

    @Test
    fun `onSave с custom args НЕ выставляет defaultAccepted`() = runTest(dispatcher) {
        advanceUntilIdle()
        vm.onArgsChange("-Ku -An -d4")
        vm.onSave()
        advanceUntilIdle()
        assertEquals(emptyList<Boolean>(), repo.defaultAcceptedUpdates)
    }

    @Test
    fun `onResetToDefault выставляет defaultAccepted=true`() = runTest(dispatcher) {
        repo.emit(SettingsModel.DEFAULT.copy(byedpiWinningArgs = "-X"))
        advanceUntilIdle()
        vm.onResetToDefault()
        advanceUntilIdle()
        assertEquals(listOf(true), repo.defaultAcceptedUpdates)
    }

    @Test
    fun `Content прокидывает defaultAccepted из модели`() = runTest(dispatcher) {
        repo.emit(SettingsModel.DEFAULT.copy(byedpiDefaultAccepted = true))
        advanceUntilIdle()
        val state = vm.uiState.value as ByeDpiSettingsUiState.Content
        assertTrue(state.defaultAccepted)
    }

    @Test
    fun `onResetToDefault сбрасывает args на default и сохраняет null`() = runTest(dispatcher) {
        repo.emit(SettingsModel.DEFAULT.copy(byedpiWinningArgs = "-X"))
        advanceUntilIdle()
        vm.onResetToDefault()
        advanceUntilIdle()
        assertEquals(listOf<String?>(null), repo.byedpiUpdates)
        val state = vm.uiState.value as ByeDpiSettingsUiState.Content
        assertEquals(EngineConfig.ByeDpi().args, state.args)
    }

    @Test
    fun `useUiMode reflects model and dirty tracks local toggle`() = runTest(dispatcher) {
        repo.emit(SettingsModel.DEFAULT.copy(byedpiUseUiMode = true))
        advanceUntilIdle()
        val initial = vm.uiState.value as ByeDpiSettingsUiState.Content
        assertTrue(initial.useUiMode)
        assertFalse(initial.dirty)

        vm.onToggleUiMode(false)

        val changed = vm.uiState.value as ByeDpiSettingsUiState.Content
        assertFalse(changed.useUiMode)
        assertTrue(changed.dirty)
    }

    @Test
    fun `model update does not overwrite unsaved useUiMode change`() = runTest(dispatcher) {
        advanceUntilIdle()
        vm.onToggleUiMode(false)
        repo.emit(SettingsModel.DEFAULT.copy(byedpiUseUiMode = true))
        advanceUntilIdle()

        val state = vm.uiState.value as ByeDpiSettingsUiState.Content
        assertFalse(state.useUiMode)
        assertTrue(state.savedUseUiMode)
    }

    @Test
    fun `uiSettings reflects model and dirty tracks local settings change`() = runTest(dispatcher) {
        val saved = ByeDpiUiSettings.DEFAULT.copy(splitPosition = 7)
        repo.emit(SettingsModel.DEFAULT.copy(byedpiUiSettings = saved))
        advanceUntilIdle()
        val initial = vm.uiState.value as ByeDpiSettingsUiState.Content
        assertEquals(saved, initial.uiSettings)
        assertFalse(initial.dirty)

        val edited = saved.copy(splitPosition = 9)
        vm.onUiSettingsChange(edited)

        val changed = vm.uiState.value as ByeDpiSettingsUiState.Content
        assertEquals(edited, changed.uiSettings)
        assertTrue(changed.dirty)
    }

    @Test
    fun `onSave persists useUiMode and uiSettings`() = runTest(dispatcher) {
        val edited = ByeDpiUiSettings.DEFAULT.copy(splitPosition = 11)
        advanceUntilIdle()
        vm.onToggleUiMode(true)
        vm.onUiSettingsChange(edited)

        vm.onSave()
        advanceUntilIdle()

        assertEquals(listOf(true), repo.useUiModeUpdates)
        assertEquals(listOf(edited), repo.uiSettingsUpdates)
    }

    @Test
    fun `onResetToDefault resets uiSettings in state and repository`() = runTest(dispatcher) {
        val edited = ByeDpiUiSettings.DEFAULT.copy(splitPosition = 11)
        repo.emit(SettingsModel.DEFAULT.copy(byedpiUiSettings = edited))
        advanceUntilIdle()

        vm.onResetToDefault()
        advanceUntilIdle()

        val state = vm.uiState.value as ByeDpiSettingsUiState.Content
        assertEquals(ByeDpiUiSettings.DEFAULT, state.uiSettings)
        assertEquals(listOf(ByeDpiUiSettings.DEFAULT), repo.uiSettingsUpdates)
    }
}

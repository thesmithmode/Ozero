package ru.ozero.app.ui.splittunnel

import androidx.lifecycle.viewModelScope
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.corestorage.entity.AppSplitRule
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class SplitTunnelModeWriteRecoveryTest : SplitTunnelViewModelFixture() {
    @Test
    fun `failed mode choice retains saved mode and app rules and can be retried`() = runTest {
        settings.setSplitMode(SplitTunnelMode.ALLOWLIST)
        val rules = listOf(AppSplitRule("com.user.foo", false), AppSplitRule("com.user.bar", true))
        dao.emit(rules)
        val storage = ModeStore(settings)
        storage.beforeWrite = { throw IOException("fixture disk unavailable") }
        val vm = SplitTunnelViewModel(apps, dao, storage, tunnelController)
        try {
            advanceUntilIdle()
            vm.onModeChange(SplitTunnelMode.BLOCKLIST)
            advanceUntilIdle()
            assertEquals(listOf(SplitTunnelMode.BLOCKLIST), storage.attempts)
            assertEquals(SplitTunnelMode.ALLOWLIST, settings.settings.first().splitMode)
            assertEquals(SplitTunnelMode.ALLOWLIST, assertIs<SplitTunnelUiState.Content>(vm.uiState.value).mode)
            assertEquals(rules, dao.flow.value)

            storage.beforeWrite = {}
            vm.onModeChange(SplitTunnelMode.BLOCKLIST)
            advanceUntilIdle()
            val committed = assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
            assertEquals(SplitTunnelMode.BLOCKLIST, settings.settings.first().splitMode)
            assertEquals(SplitTunnelMode.BLOCKLIST, committed.mode)
            assertEquals(listOf("com.user.bar"), committed.apps.filter { it.included }.map { it.packageName })
            assertEquals(rules, dao.flow.value)
            assertEquals(List(2) { SplitTunnelMode.BLOCKLIST }, storage.attempts)
        } finally {
            vm.viewModelScope.cancel()
            runCurrent()
        }
    }

    @Test
    fun `failed legacy migration keeps the screen usable for a later mode choice`() = runTest {
        settings.setSplitMode(SplitTunnelMode.BYPASS_LAN)
        val storage = ModeStore(settings)
        storage.beforeWrite = { throw IOException("fixture migration write unavailable") }
        val vm = SplitTunnelViewModel(apps, dao, storage, tunnelController)
        try {
            advanceUntilIdle()
            assertEquals(SplitTunnelMode.BYPASS_LAN, settings.settings.first().splitMode)
            assertEquals(SplitTunnelMode.ALL, assertIs<SplitTunnelUiState.Content>(vm.uiState.value).mode)

            storage.beforeWrite = {}
            vm.onModeChange(SplitTunnelMode.ALLOWLIST)
            advanceUntilIdle()
            assertEquals(SplitTunnelMode.ALLOWLIST, settings.settings.first().splitMode)
            assertEquals(SplitTunnelMode.ALLOWLIST, assertIs<SplitTunnelUiState.Content>(vm.uiState.value).mode)
            assertEquals(listOf(SplitTunnelMode.ALL, SplitTunnelMode.ALLOWLIST), storage.attempts)
        } finally {
            vm.viewModelScope.cancel()
            runCurrent()
        }
    }

    @Test
    fun `a delayed legacy write cannot overwrite an already requested user mode`() = runTest {
        settings.setSplitMode(SplitTunnelMode.BYPASS_LAN)
        val storage = ModeStore(settings)
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        storage.beforeWrite = { mode ->
            if (mode == SplitTunnelMode.ALL) {
                started.complete(Unit)
                finish.await()
            }
        }
        val vm = SplitTunnelViewModel(apps, dao, storage, tunnelController)
        try {
            advanceUntilIdle()
            assertTrue(started.isCompleted)
            vm.onModeChange(SplitTunnelMode.BLOCKLIST)
            advanceUntilIdle()
            assertEquals(listOf(SplitTunnelMode.ALL), storage.attempts)
            finish.complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf(SplitTunnelMode.ALL, SplitTunnelMode.BLOCKLIST), storage.attempts)
            assertEquals(SplitTunnelMode.BLOCKLIST, settings.settings.first().splitMode)
            assertEquals(SplitTunnelMode.BLOCKLIST, assertIs<SplitTunnelUiState.Content>(vm.uiState.value).mode)
        } finally {
            finish.complete(Unit)
            vm.viewModelScope.cancel()
            runCurrent()
        }
    }

    private class ModeStore(private val stored: SettingsRepository) : SettingsRepository by stored {
        val attempts = mutableListOf<SplitTunnelMode>()
        var beforeWrite: suspend (SplitTunnelMode) -> Unit = {}
        override suspend fun migrateLegacySplitMode() {
            attempts += SplitTunnelMode.ALL
            beforeWrite(SplitTunnelMode.ALL)
            stored.migrateLegacySplitMode()
        }

        override suspend fun setSplitMode(mode: SplitTunnelMode) {
            attempts += mode
            beforeWrite(mode)
            stored.setSplitMode(mode)
        }
    }
}

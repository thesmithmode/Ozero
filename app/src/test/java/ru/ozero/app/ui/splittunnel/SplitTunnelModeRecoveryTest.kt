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

@OptIn(ExperimentalCoroutinesApi::class)
internal class SplitTunnelModeRecoveryTest : SplitTunnelViewModelFixture() {
    @Test
    fun `queued mode choice succeeds after earlier write fails without changing app rules`() = runTest {
        settings.setSplitMode(SplitTunnelMode.ALLOWLIST)
        val rules = listOf(AppSplitRule("com.user.foo", false), AppSplitRule("com.user.bar", true))
        dao.emit(rules)
        val release = CompletableDeferred<Unit>()
        val attempts = mutableListOf<SplitTunnelMode>()
        val backing = settings
        val storage = object : SettingsRepository by backing {
            override suspend fun setSplitMode(mode: SplitTunnelMode) {
                attempts += mode
                if (mode == SplitTunnelMode.ALL) {
                    release.await()
                    throw IOException("fixture disk unavailable")
                }
                backing.setSplitMode(mode)
            }
        }
        val vm = SplitTunnelViewModel(apps, dao, storage, tunnelController)
        try {
            advanceUntilIdle()
            vm.onModeChange(SplitTunnelMode.ALL)
            runCurrent()
            vm.onModeChange(SplitTunnelMode.BLOCKLIST)
            runCurrent()
            assertEquals(listOf(SplitTunnelMode.ALL), attempts)
            assertEquals(SplitTunnelMode.ALLOWLIST, assertIs<SplitTunnelUiState.Content>(vm.uiState.value).mode)
            release.complete(Unit)
            advanceUntilIdle()
            val state = assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
            assertEquals(listOf(SplitTunnelMode.ALL, SplitTunnelMode.BLOCKLIST), attempts)
            assertEquals(SplitTunnelMode.BLOCKLIST, settings.settings.first().splitMode)
            assertEquals(SplitTunnelMode.BLOCKLIST, state.mode)
            assertEquals(listOf("com.user.bar"), state.apps.filter { it.included }.map { it.packageName })
            assertEquals(rules, dao.flow.value)
        } finally {
            release.complete(Unit)
            vm.viewModelScope.cancel()
            runCurrent()
        }
    }
}

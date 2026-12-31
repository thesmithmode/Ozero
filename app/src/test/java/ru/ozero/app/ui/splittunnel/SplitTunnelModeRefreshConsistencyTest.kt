package ru.ozero.app.ui.splittunnel

import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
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
internal class SplitTunnelModeRefreshConsistencyTest : SplitTunnelViewModelFixture() {
    @Test
    fun `legacy mode never becomes visible while its persistent migration is delayed`() = runTest {
        val legacy = SplitTunnelTestSettings()
        legacy.setSplitMode(SplitTunnelMode.BYPASS_LAN)
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val delayed = object : SettingsRepository by legacy {
            override suspend fun setSplitMode(mode: SplitTunnelMode) {
                started.complete(Unit)
                finish.await()
                legacy.setSplitMode(mode)
            }
        }
        val vm = SplitTunnelViewModel(SplitTunnelTestApps(sample), SplitTunnelTestRuleDao(), delayed, tunnelController)
        try {
            advanceUntilIdle()
            assertTrue(started.isCompleted)
            assertEquals(SplitTunnelMode.BYPASS_LAN, legacy.settings.first().splitMode)
            val pending = assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
            assertEquals(SplitTunnelMode.ALL, pending.mode)
            assertEquals(sample.map { it.packageName }.toSet(), pending.apps.map { it.packageName }.toSet())

            finish.complete(Unit)
            advanceUntilIdle()
            assertEquals(SplitTunnelMode.ALL, legacy.settings.first().splitMode)
            assertEquals(pending, vm.uiState.value)
        } finally {
            finish.complete(Unit)
            vm.viewModelScope.cancel()
            runCurrent()
        }
    }

    @Test
    fun `mode and independent choices survive package removal and reinstallation during a refresh`() = runTest {
        val foo = AppSplitRule("com.user.foo", isExcluded = false)
        val bar = AppSplitRule("com.user.bar", isExcluded = true)
        val system = AppSplitRule("com.android.system", isExcluded = true)
        settings.setSplitMode(SplitTunnelMode.ALLOWLIST)
        dao.emit(listOf(foo, bar))
        val provider = ChangingApps(sample)
        val vm = createViewModel(provider)
        advanceUntilIdle()
        val before = assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
        assertEquals(listOf(foo.packageName), before.apps.filter { it.included }.map { it.packageName })

        provider.changed()
        advanceUntilIdle()
        vm.onModeChange(SplitTunnelMode.BLOCKLIST)
        advanceUntilIdle()
        vm.onToggleApp(system.packageName, checked = true)
        advanceUntilIdle()
        val inFlight = assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
        assertEquals(SplitTunnelMode.BLOCKLIST, inFlight.mode)
        assertEquals(
            setOf(bar.packageName, system.packageName),
            inFlight.apps.filter {
                it.included
            }.map { it.packageName }.toSet()
        )

        val updatedSystem = sample.single {
            it.packageName == system.packageName
        }.copy(label = "System updated")
        val removed = listOf(sample.first(), updatedSystem, InstalledApp("com.user.new", "New", false))
        provider.refreshes[0].complete(removed)
        advanceUntilIdle()
        val afterRemoval = assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
        assertEquals(SplitTunnelMode.BLOCKLIST, afterRemoval.mode)
        assertEquals(listOf(system.packageName), afterRemoval.apps.filter { it.included }.map { it.packageName })
        assertEquals(setOf(foo, bar, system), dao.flow.value.toSet())

        provider.changed()
        advanceUntilIdle()
        provider.refreshes[1].complete(
            removed + sample.single { it.packageName == bar.packageName }.copy(label = "Bar reinstalled")
        )
        advanceUntilIdle()
        val reinstalled = assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
        assertEquals(
            setOf(bar.packageName, system.packageName),
            reinstalled.apps.filter {
                it.included
            }.map { it.packageName }.toSet()
        )
        vm.onModeChange(SplitTunnelMode.ALLOWLIST)
        advanceUntilIdle()
        val allow = assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
        assertEquals(listOf(foo.packageName), allow.apps.filter { it.included }.map { it.packageName })
        assertEquals(setOf(foo, bar, system), dao.flow.value.toSet())
    }

    private class ChangingApps(private val initial: List<InstalledApp>) : AppListProvider {
        private val events = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        override val packageChanges: Flow<Unit> = events.asSharedFlow()
        val refreshes = mutableListOf<CompletableDeferred<List<InstalledApp>>>()
        override suspend fun loadApps() = initial
        override suspend fun refreshApps(): List<InstalledApp> =
            CompletableDeferred<List<InstalledApp>>().also { refreshes += it }.await()
        override suspend fun loadIcon(packageName: String): ImageBitmap? = null
        fun changed() {
            check(events.tryEmit(Unit))
        }
    }
}

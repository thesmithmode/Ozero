package ru.ozero.app.ui.splittunnel

import androidx.compose.ui.graphics.ImageBitmap
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.corestorage.entity.AppSplitRule
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class SplitTunnelAppListViewModelTest : SplitTunnelViewModelFixture() {
    @Test
    fun `initial state Loading until apps loaded`() = runTest {
        assertIs<SplitTunnelUiState.Loading>(viewModel.uiState.value)
    }

    @Test
    fun `state остаётся Loading пока loadApps не завершён даже после combine pass`() = runTest {
        val gated = GatedAppListProvider()
        val gatedVm = createViewModel(gated, dao)

        advanceUntilIdle()

        assertIs<SplitTunnelUiState.Loading>(
            gatedVm.uiState.value,
            "uiState must remain Loading until loadApps completes — empty apps must NOT " +
                "produce Content. Реальный device эмитит Content(empty) сразу из-за combine " +
                "над MutableStateFlow(emptyList()) — sentinel против этого паттерна.",
        )

        gated.complete(sample)
        advanceUntilIdle()

        val state = assertIs<SplitTunnelUiState.Content>(gatedVm.uiState.value)
        assertEquals(3, state.apps.size)
    }

    @Test
    fun `apps load + dao + settings combine to Content`() = runTest {
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertIs<SplitTunnelUiState.Content>(state)
        assertEquals(SplitTunnelMode.ALL, state.mode)
        assertEquals(3, state.apps.size)
        assertTrue(state.apps.all { !it.included })
    }

    @Test
    fun `onQuery filters apps case-insensitive`() = runTest {
        advanceUntilIdle()

        viewModel.onQuery("foo")
        advanceUntilIdle()

        val state = viewModel.uiState.value as SplitTunnelUiState.Content
        assertEquals("foo", state.query)
        assertEquals(listOf("com.user.foo"), state.apps.map { it.packageName })
    }

    @Test
    fun `onQuery blank keeps all apps`() = runTest {
        advanceUntilIdle()

        viewModel.onQuery("")
        advanceUntilIdle()

        val state = viewModel.uiState.value as SplitTunnelUiState.Content
        assertEquals("", state.query)
        assertEquals(3, state.apps.size)
    }

    @Test
    fun `refreshApps keeps content query and selected rules while refresh is in flight`() = runTest {
        val refreshProvider = RefreshGatedAppListProvider(sample)
        val vm = createViewModel(refreshProvider, dao)
        advanceUntilIdle()
        vm.onQuery("foo")
        dao.emit(listOf(AppSplitRule("com.user.foo", isExcluded = false)))
        advanceUntilIdle()

        vm.refreshApps()
        advanceUntilIdle()

        val inFlight = assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
        assertEquals("foo", inFlight.query)
        assertEquals(1, inFlight.selectedCount)
        assertEquals(listOf("com.user.foo"), inFlight.apps.map { it.packageName })

        refreshProvider.completeRefresh(
            listOf(
                InstalledApp("com.user.foo", "Foo Updated", isSystem = false),
                InstalledApp("com.user.baz", "Baz", isSystem = false),
            ),
        )
        advanceUntilIdle()

        val refreshed = assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
        assertEquals("foo", refreshed.query)
        assertEquals(1, refreshed.selectedCount)
        assertTrue(refreshed.apps.single { it.packageName == "com.user.foo" }.included)
    }

    @Test
    fun `onResume triggers refreshApps`() = runTest {
        val refreshProvider = RefreshCountingAppListProvider(sample)
        val vm = createViewModel(refreshProvider, dao)
        advanceUntilIdle()

        vm.onResume()
        advanceUntilIdle()

        assertEquals(1, refreshProvider.refreshCalls)
    }

    @Test
    fun `loadIcon delegates to provider`() = runTest {
        val icon = mockk<ImageBitmap>()
        val provider = IconProvidingAppListProvider(sample, icon)
        val vm = createViewModel(provider, dao)
        advanceUntilIdle()

        assertEquals(icon, vm.loadIcon("com.user.foo"))
    }

    @Test
    fun `loadIcon returns null when provider has no icon`() = runTest {
        advanceUntilIdle()

        assertEquals(null, viewModel.loadIcon("com.user.bar"))
    }

    @Test
    fun `onQuery matches label and package name`() = runTest {
        advanceUntilIdle()

        viewModel.onQuery("sys")
        advanceUntilIdle()

        val byLabel = viewModel.uiState.value as SplitTunnelUiState.Content
        assertEquals(listOf("com.android.system"), byLabel.apps.map { it.packageName })

        viewModel.onQuery("bar")
        advanceUntilIdle()

        val byPackage = viewModel.uiState.value as SplitTunnelUiState.Content
        assertEquals(listOf("com.user.bar"), byPackage.apps.map { it.packageName })
    }

    @Test
    fun `packageChanges triggers refreshApps without resetting current content`() = runTest {
        val refreshProvider = RefreshGatedAppListProvider(sample)
        val vm = createViewModel(refreshProvider, dao)
        advanceUntilIdle()
        vm.onQuery("bar")
        advanceUntilIdle()

        refreshProvider.emitPackageChange()
        advanceUntilIdle()

        assertEquals(1, refreshProvider.refreshCalls)
        val inFlight = assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
        assertEquals("bar", inFlight.query)
        assertEquals(listOf("com.user.bar"), inFlight.apps.map { it.packageName })

        refreshProvider.completeRefresh(
            listOf(
                InstalledApp("com.user.bar", "Bar Updated", isSystem = false),
                InstalledApp("com.user.new", "New", isSystem = false),
            ),
        )
        advanceUntilIdle()

        val refreshed = assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
        assertEquals("bar", refreshed.query)
        assertEquals(listOf("com.user.bar"), refreshed.apps.map { it.packageName })
    }

    @Test
    fun `package icon revision reaches a selected row even when its metadata is unchanged`() = runTest {
        val refreshProvider = RefreshGatedAppListProvider(sample)
        val vm = createViewModel(refreshProvider, dao)
        advanceUntilIdle()
        vm.onQuery("foo")
        dao.emit(listOf(AppSplitRule("com.user.foo", isExcluded = false)))
        advanceUntilIdle()
        val before = assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
        val original = before.apps.single()
        assertTrue(original.included)

        refreshProvider.emitPackageChange()
        advanceUntilIdle()
        refreshProvider.completeRefresh(
            sample.map {
                if (it.packageName == original.packageName) it.copy(iconRevision = 7) else it
            },
        )
        advanceUntilIdle()

        val refreshed = assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
        assertEquals(before.copy(apps = listOf(original.copy(iconRevision = 7))), refreshed)
    }

    @Test
    fun `stale slower refresh result не перетирает более свежий refresh`() = runTest {
        val refreshProvider = MultiRefreshGatedAppListProvider(sample)
        val vm = createViewModel(refreshProvider, dao)
        advanceUntilIdle()

        vm.refreshApps()
        vm.refreshApps()
        advanceUntilIdle()

        refreshProvider.completeRefresh(
            1,
            listOf(InstalledApp("com.user.fresh", "Fresh", isSystem = false)),
        )
        advanceUntilIdle()

        val fresh = assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
        assertEquals(listOf("com.user.fresh"), fresh.apps.map { it.packageName })

        refreshProvider.completeRefresh(
            0,
            listOf(InstalledApp("com.user.stale", "Stale", isSystem = false)),
        )
        advanceUntilIdle()

        val afterStale = assertIs<SplitTunnelUiState.Content>(vm.uiState.value)
        assertEquals(listOf("com.user.fresh"), afterStale.apps.map { it.packageName })
    }

    private class GatedAppListProvider : AppListProvider {
        private val signal = CompletableDeferred<List<InstalledApp>>()
        override val packageChanges: Flow<Unit> = MutableSharedFlow<Unit>()
        override suspend fun loadApps(): List<InstalledApp> = signal.await()
        override suspend fun refreshApps(): List<InstalledApp> = signal.await()
        override suspend fun loadIcon(packageName: String): androidx.compose.ui.graphics.ImageBitmap? = null
        fun complete(apps: List<InstalledApp>) {
            signal.complete(apps)
        }
    }

    private class RefreshCountingAppListProvider(apps: List<InstalledApp>) : AppListProvider {
        private val events = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        private var currentApps = apps
        var refreshCalls = 0
        override val packageChanges: Flow<Unit> = events.asSharedFlow()
        override suspend fun loadApps(): List<InstalledApp> = currentApps
        override suspend fun refreshApps(): List<InstalledApp> {
            refreshCalls += 1
            return currentApps
        }
        override suspend fun loadIcon(packageName: String): androidx.compose.ui.graphics.ImageBitmap? = null
    }

    private class IconProvidingAppListProvider(
        apps: List<InstalledApp>,
        private val icon: ImageBitmap,
    ) : AppListProvider {
        private val events = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        private val currentApps = apps
        override val packageChanges: Flow<Unit> = events.asSharedFlow()
        override suspend fun loadApps(): List<InstalledApp> = currentApps
        override suspend fun refreshApps(): List<InstalledApp> = currentApps
        override suspend fun loadIcon(packageName: String): androidx.compose.ui.graphics.ImageBitmap? =
            if (packageName == "com.user.foo") icon else null
    }

    private class RefreshGatedAppListProvider(initialApps: List<InstalledApp>) : AppListProvider {
        private val events = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        private var currentApps = initialApps
        private var refreshSignal = CompletableDeferred<List<InstalledApp>>()
        var refreshCalls = 0
        override val packageChanges: Flow<Unit> = events.asSharedFlow()
        override suspend fun loadApps(): List<InstalledApp> = currentApps
        override suspend fun refreshApps(): List<InstalledApp> {
            refreshCalls += 1
            val refreshed = refreshSignal.await()
            currentApps = refreshed
            refreshSignal = CompletableDeferred()
            return refreshed
        }
        override suspend fun loadIcon(packageName: String): androidx.compose.ui.graphics.ImageBitmap? = null
        fun completeRefresh(apps: List<InstalledApp>) {
            refreshSignal.complete(apps)
        }
        fun emitPackageChange() {
            events.tryEmit(Unit)
        }
    }

    private class MultiRefreshGatedAppListProvider(initialApps: List<InstalledApp>) : AppListProvider {
        private val events = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        private var currentApps = initialApps
        private val refreshSignals = mutableListOf<CompletableDeferred<List<InstalledApp>>>()
        override val packageChanges: Flow<Unit> = events.asSharedFlow()
        override suspend fun loadApps(): List<InstalledApp> = currentApps
        override suspend fun refreshApps(): List<InstalledApp> {
            val signal = CompletableDeferred<List<InstalledApp>>()
            refreshSignals += signal
            val refreshed = signal.await()
            currentApps = refreshed
            return refreshed
        }
        override suspend fun loadIcon(packageName: String): androidx.compose.ui.graphics.ImageBitmap? = null
        fun completeRefresh(index: Int, apps: List<InstalledApp>) {
            refreshSignals[index].complete(apps)
        }
    }
}

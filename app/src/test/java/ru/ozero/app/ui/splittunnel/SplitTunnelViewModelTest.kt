package ru.ozero.app.ui.splittunnel

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.EngineId
import ru.ozero.corestorage.entity.AppSplitRule
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class SplitTunnelViewModelTest : SplitTunnelViewModelFixture() {
    @Test
    fun `existing dao rules mark apps as included`() = runTest {
        dao.emit(listOf(AppSplitRule("com.user.foo", isExcluded = false)))
        advanceUntilIdle()

        val state = viewModel.uiState.value as SplitTunnelUiState.Content
        assertTrue(state.apps.first { it.packageName == "com.user.foo" }.included)
        assertTrue(state.apps.none { it.packageName == "com.user.bar" && it.included })
    }

    @Test
    fun `onModeChange forwards to settings repository`() = runTest {
        advanceUntilIdle()
        viewModel.onModeChange(SplitTunnelMode.ALLOWLIST)
        advanceUntilIdle()

        assertEquals(listOf(SplitTunnelMode.ALLOWLIST), settings.modeUpdates)
    }

    @Test
    fun `onToggleApp adds rule when not included`() = runTest {
        advanceUntilIdle()
        viewModel.onToggleApp("com.user.foo", checked = true)
        advanceUntilIdle()

        val rule = dao.upserts.first { it.packageName == "com.user.foo" }
        assertEquals(false, rule.isExcluded, "ALL mode toggle → isExcluded=false (allowlist)")
    }

    @Test
    fun `onToggleApp в BLOCKLIST режиме вставляет isExcluded=true`() = runTest {
        settings.setSplitMode(SplitTunnelMode.BLOCKLIST)
        advanceUntilIdle()

        viewModel.onToggleApp("com.user.bar", checked = true)
        advanceUntilIdle()

        val rule = dao.upserts.first { it.packageName == "com.user.bar" }
        assertEquals(true, rule.isExcluded, "BLOCKLIST mode toggle → isExcluded=true")
    }

    @Test
    fun `onToggleApp в ALLOWLIST режиме вставляет isExcluded=false`() = runTest {
        settings.setSplitMode(SplitTunnelMode.ALLOWLIST)
        advanceUntilIdle()

        viewModel.onToggleApp("com.user.foo", checked = true)
        advanceUntilIdle()

        val rule = dao.upserts.first { it.packageName == "com.user.foo" }
        assertEquals(false, rule.isExcluded, "ALLOWLIST mode toggle → isExcluded=false")
    }

    @Test
    fun `BLOCKLIST mode показывает isExcluded=true как included, isExcluded=false — нет`() = runTest {
        settings.setSplitMode(SplitTunnelMode.BLOCKLIST)
        dao.emit(
            listOf(
                AppSplitRule("com.user.foo", isExcluded = false),
                AppSplitRule("com.user.bar", isExcluded = true),
            ),
        )
        val vm = SplitTunnelViewModel(apps, dao, settings, tunnelController)
        advanceUntilIdle()

        val state = vm.uiState.value as SplitTunnelUiState.Content
        val barRow = state.apps.first { it.packageName == "com.user.bar" }
        val fooRow = state.apps.first { it.packageName == "com.user.foo" }
        assertTrue(barRow.included, "blocklist entry должен быть included в BLOCKLIST mode")
        assertTrue(!fooRow.included, "allowlist entry НЕ должен быть included в BLOCKLIST mode")
    }

    @Test
    fun `ALLOWLIST mode не показывает isExcluded=true как included`() = runTest {
        settings.setSplitMode(SplitTunnelMode.ALLOWLIST)
        dao.emit(
            listOf(
                AppSplitRule("com.user.foo", isExcluded = false),
                AppSplitRule("com.user.bar", isExcluded = true),
            ),
        )
        val vm = SplitTunnelViewModel(apps, dao, settings, tunnelController)
        advanceUntilIdle()

        val state = vm.uiState.value as SplitTunnelUiState.Content
        val fooRow = state.apps.first { it.packageName == "com.user.foo" }
        val barRow = state.apps.first { it.packageName == "com.user.bar" }
        assertTrue(fooRow.included, "allowlist entry included в ALLOWLIST mode")
        assertTrue(!barRow.included, "blocklist entry НЕ included в ALLOWLIST mode")
    }

    @Test
    fun `переключение режимов сохраняет оба списка независимо`() = runTest {
        settings.setSplitMode(SplitTunnelMode.ALLOWLIST)
        dao.emit(
            listOf(
                AppSplitRule("com.user.foo", isExcluded = false),
                AppSplitRule("com.user.bar", isExcluded = true),
            ),
        )
        val vm = SplitTunnelViewModel(apps, dao, settings, tunnelController)
        advanceUntilIdle()

        val allowlistState = vm.uiState.value as SplitTunnelUiState.Content
        assertEquals(1, allowlistState.selectedCount, "ALLOWLIST: только foo (isExcluded=false)")

        settings.setSplitMode(SplitTunnelMode.BLOCKLIST)
        advanceUntilIdle()

        val blocklistState = vm.uiState.value as SplitTunnelUiState.Content
        assertEquals(1, blocklistState.selectedCount, "BLOCKLIST: только bar (isExcluded=true)")
    }

    @Test
    fun `onToggleApp removes rule when unchecked`() = runTest {
        dao.emit(listOf(AppSplitRule("com.user.foo", isExcluded = false)))
        advanceUntilIdle()

        viewModel.onToggleApp("com.user.foo", checked = false)
        advanceUntilIdle()

        assertEquals(listOf("com.user.foo"), dao.deletes)
    }

    @Test
    fun `selectedCount reflects included apps`() = runTest {
        dao.emit(
            listOf(
                AppSplitRule("com.user.foo", isExcluded = false),
                AppSplitRule("com.user.bar", isExcluded = false),
            ),
        )
        advanceUntilIdle()

        val state = viewModel.uiState.value as SplitTunnelUiState.Content
        assertEquals(2, state.selectedCount)
    }

    @Test
    fun `selectedCount zero when no rules`() = runTest {
        advanceUntilIdle()

        val state = viewModel.uiState.value as SplitTunnelUiState.Content
        assertEquals(0, state.selectedCount)
    }

    @Test
    fun `onClearAll deletes current mode rules`() = runTest {
        dao.emit(
            listOf(
                AppSplitRule("com.user.foo", isExcluded = false),
                AppSplitRule("com.user.bar", isExcluded = false),
            ),
        )
        advanceUntilIdle()

        viewModel.onClearAll()
        advanceUntilIdle()

        assertEquals(listOf("com.user.foo", "com.user.bar").sorted(), dao.deletes.sorted())
    }

    @Test
    fun `onClearAll in BLOCKLIST mode preserves allowlist rules`() = runTest {
        settings.setSplitMode(SplitTunnelMode.BLOCKLIST)
        dao.emit(
            listOf(
                AppSplitRule("com.user.foo", isExcluded = false),
                AppSplitRule("com.user.bar", isExcluded = true),
            ),
        )
        val vm = SplitTunnelViewModel(apps, dao, settings, tunnelController)
        advanceUntilIdle()

        vm.onClearAll()
        advanceUntilIdle()

        assertEquals(listOf("com.user.bar"), dao.deletes)
        assertEquals(listOf(AppSplitRule("com.user.foo", isExcluded = false)), dao.flow.value)
    }

    @Test
    fun `onClearAll noop when no rules`() = runTest {
        advanceUntilIdle()

        viewModel.onClearAll()
        advanceUntilIdle()

        assertEquals(emptyList<String>(), dao.deletes)
    }

    @Test
    fun `onClearAll игнорируется когда tunnel не Idle`() = runTest {
        dao.emit(
            listOf(
                AppSplitRule("com.user.foo", isExcluded = false),
                AppSplitRule("com.user.bar", isExcluded = false),
            ),
        )
        tunnelController.onProbing(EngineId.BYEDPI)
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, socksPort = 1080)
        advanceUntilIdle()

        viewModel.onClearAll()
        advanceUntilIdle()

        assertEquals(emptyList<String>(), dao.deletes, "Connected → clear all игнор")
        assertEquals(2, dao.flow.value.size)
    }

    @Test
    fun `included apps всплывают наверх списка`() = runTest {
        dao.emit(listOf(AppSplitRule("com.user.foo", isExcluded = false)))
        advanceUntilIdle()

        val state = viewModel.uiState.value as SplitTunnelUiState.Content
        assertEquals(
            "com.user.foo",
            state.apps.first().packageName,
            "Включённые приложения обязаны быть сверху — UX порт PORTAL_WG. Got: " +
                state.apps.map { it.packageName },
        )
        assertTrue(state.apps.first().included)
    }

    @Test
    fun `BYPASS_LAN persisted мигрирует в ALL — UI не показывает 4й таб`() = runTest {
        settings.modeUpdates.clear()
        settings.setSplitMode(SplitTunnelMode.BYPASS_LAN)
        val vm = SplitTunnelViewModel(apps, dao, settings, tunnelController)
        advanceUntilIdle()

        val state = vm.uiState.value as SplitTunnelUiState.Content
        assertEquals(SplitTunnelMode.ALL, state.mode, "BYPASS_LAN persisted → ALL в UI")
        assertTrue(
            settings.modeUpdates.contains(SplitTunnelMode.ALL),
            "VM обязана записать ALL в settings когда обнаружила BYPASS_LAN — миграция " +
                "(BYPASS_LAN скрыт из UI tabs). modeUpdates=${settings.modeUpdates}",
        )
    }

    @Test
    fun `onModeChange BYPASS_LAN игнорируется — UI больше не предлагает этот режим`() = runTest {
        advanceUntilIdle()
        settings.modeUpdates.clear()

        viewModel.onModeChange(SplitTunnelMode.BYPASS_LAN)
        advanceUntilIdle()

        assertEquals(
            emptyList<SplitTunnelMode>(),
            settings.modeUpdates,
            "onModeChange(BYPASS_LAN) обязан быть no-op — режим скрыт из UI tabs.",
        )
    }

    @Test
    fun `editable=true когда tunnel Idle`() = runTest {
        advanceUntilIdle()
        val state = viewModel.uiState.value as SplitTunnelUiState.Content
        assertTrue(state.editable, "Idle → editable=true")
    }

    @Test
    fun `editable=false когда tunnel Connected`() = runTest {
        tunnelController.onProbing(EngineId.BYEDPI)
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, socksPort = 1080)
        advanceUntilIdle()
        val state = viewModel.uiState.value as SplitTunnelUiState.Content
        assertTrue(!state.editable, "Connected → editable=false (без редактирования при VPN ON)")
    }

    @Test
    fun `onModeChange игнорируется когда tunnel не Idle`() = runTest {
        tunnelController.onProbing(EngineId.BYEDPI)
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, socksPort = 1080)
        advanceUntilIdle()
        settings.modeUpdates.clear()

        viewModel.onModeChange(SplitTunnelMode.ALLOWLIST)
        advanceUntilIdle()

        assertEquals(
            emptyList<SplitTunnelMode>(),
            settings.modeUpdates,
            "onModeChange при Connected — no-op (sentinel против race с Snapshot)",
        )
    }

    @Test
    fun `onToggleApp игнорируется когда tunnel не Idle`() = runTest {
        tunnelController.onProbing(EngineId.BYEDPI)
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, socksPort = 1080)
        advanceUntilIdle()

        viewModel.onToggleApp("com.user.foo", checked = true)
        advanceUntilIdle()

        assertEquals(emptyList<AppSplitRule>(), dao.upserts, "Connected → toggle игнор")
    }

    @Test
    fun `onToggleApp deletes nothing when tunnel not Idle`() = runTest {
        tunnelController.onProbing(EngineId.BYEDPI)
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, socksPort = 1080)
        advanceUntilIdle()

        viewModel.onToggleApp("com.user.foo", checked = false)
        advanceUntilIdle()

        assertEquals(emptyList<String>(), dao.deletes)
    }
}

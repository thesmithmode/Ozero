package ru.ozero.app.ui.backup

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.corebackup.AppBackupData
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.corebackup.BackupCategory
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroupAction
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BackupRoutingImportTest {
    private val dispatcher = StandardTestDispatcher()
    private val manager = mockk<AppBackupManager>(relaxed = true)
    private val uri = mockk<Uri>(relaxed = true)
    private val general = setOf(BackupCategory.GENERAL_SETTINGS)
    private val both = general + BackupCategory.SPLIT_TUNNEL

    @BeforeEach
    fun setMainDispatcher() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterEach
    fun resetMainDispatcher() {
        Dispatchers.resetMain()
    }

    @Test
    fun `invalid selected policy prevents all writes without exposing private backup contents`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        val unsupported = RoutingConfigCodec.toJson(RoutingConfig(finalAction = RoutingGroupAction.engine("warp")))
        for (routing in listOf("{private-test-marker", unsupported)) {
            vm.beginImport(context(routing), uri)
            advanceUntilIdle()
            val pending = assertIs<BackupUiState.PendingImport>(vm.uiState.value)
            assertTrue(BackupCategory.SPLIT_TUNNEL in pending.availableCategories)
            vm.confirmImport(both)
            advanceUntilIdle()
            val message = assertIs<BackupUiState.Error>(vm.uiState.value).message
            assertTrue(message.contains("Ничего не изменено"))
            assertFalse(message.contains("private-test-marker"))
            coVerify(exactly = 0) { manager.import(any(), any()) }
        }
    }

    @Test
    fun `unselected broken policy does not block unrelated settings`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        vm.beginImport(context("{broken"), uri)
        advanceUntilIdle()
        vm.confirmImport(general)
        advanceUntilIdle()
        assertIs<BackupUiState.ImportSuccess>(vm.uiState.value)
        coVerify(exactly = 1) { manager.import(any(), general) }
    }

    @Test
    fun `explicit reset and supported Android policy retain selected routing`() = runTest(dispatcher) {
        val vm = BackupViewModel(manager, dispatcher)
        for (routing in listOf("", RoutingConfigCodec.toJson(RoutingConfig()))) {
            vm.beginImport(context(routing), uri)
            advanceUntilIdle()
            vm.confirmImport(both)
            advanceUntilIdle()
            assertIs<BackupUiState.ImportSuccess>(vm.uiState.value)
            coVerify(exactly = 1) { manager.import(match { it.settings.routingConfigJson == routing }, both) }
        }
    }

    private fun context(routing: String): Context {
        val settings = JSONObject().put("ipv6Enabled", true).put("routingConfigJson", routing)
        val bytes = JSONObject().put("version", AppBackupData.CURRENT_VERSION).put("settings", settings)
            .toString().toByteArray(Charsets.UTF_8)
        val resolver = mockk<ContentResolver>()
        every { resolver.openInputStream(uri) } answers { bytes.inputStream() }
        return mockk { every { contentResolver } returns resolver }
    }
}

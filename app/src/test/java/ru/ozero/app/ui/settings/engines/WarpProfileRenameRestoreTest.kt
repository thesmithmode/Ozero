package ru.ozero.app.ui.settings.engines

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.app.R
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.corebackup.BackupCategory
import ru.ozero.corestorage.dao.AppSplitRuleDao
import ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpConfigSlotStore
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WarpProfileRenameRestoreTest : WarpEngineSettingsTestFixtures() {
    @TempDir
    lateinit var directory: File

    @Test
    fun renamingWhileConfirmedBackupReplacesSameSlotPreservesRestoredFields() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val gatedStore = object : WarpConfigSlotStore by store {
            override suspend fun replaceAll(slots: List<WarpConfigSlot>) {
                entered.complete(Unit)
                release.await()
                store.replaceAll(slots)
            }
        }
        val manager = AppBackupManager(
            PreferenceDataStoreFactory.create(scope = scope) { File(directory, "general.preferences_pb") },
            gatedStore, InMemoryUrnetworkConfigStore(), mockk<AppSplitRuleDao>(),
        )
        try {
            val id = store.addSlot("Initial", sampleConfig.copy(mtu = 1280))
            val categories = setOf(BackupCategory.WARP)
            val backup = manager.export(categories)
            val original = store.slots().first().single()
            store.replaceAll(listOf(original.copy(config = original.config.copy(mtu = 1420))))
            val restoring = async { manager.import(backup, categories) }
            entered.await()
            advanceUntilIdle()
            vm.onStartEdit(id)
            val draft = assertNotNull(vm.uiState.value.editDraft)
            assertEquals("1420", draft.mtu)
            vm.onEditDraftChange(draft.copy(name = "Renamed"))

            release.complete(Unit)
            restoring.await()
            advanceUntilIdle()
            val restored = store.slots().first().single()
            assertEquals(id, restored.id)
            assertEquals(1280, restored.config.mtu)
            assertEquals("1420", assertNotNull(vm.uiState.value.editDraft).mtu)

            vm.onSaveEdit()
            advanceUntilIdle()
            val renamed = store.slots().first().single()
            assertEquals("Renamed", renamed.name)
            assertEquals(restored.config.mtu, renamed.config.mtu)
            assertTrue(renamed == restored.copy(name = "Renamed"), "Only the name should change")
            assertNull(store.lastUpdateCall)
            assertNull(vm.uiState.value.editDraft)
            assertNull(vm.uiState.value.errorMessageRes)
        } finally {
            release.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun missingSlotRenameDoesNotReportSuccessAndRetryRenamesOnlyRestoredSlot() = runTest {
        val id = store.addSlot("Initial", sampleConfig)
        val original = store.slots().first().single()
        val other = original.copy(id = "other", name = "Other", isActive = true)
        advanceUntilIdle()
        vm.onStartEdit(id)
        val draft = assertNotNull(vm.uiState.value.editDraft).copy(name = "Renamed")
        vm.onEditDraftChange(draft)
        store.replaceAll(listOf(other))
        advanceUntilIdle()
        vm.onSaveEdit()
        advanceUntilIdle()
        assertTrue(store.slots().first() == listOf(other), "Unrelated profiles must not change")
        assertEquals(draft, vm.uiState.value.editDraft)
        assertEquals(R.string.error_generic, vm.uiState.value.errorMessageRes)
        assertNull(store.lastUpdateCall)

        val restored = original.copy(config = original.config.copy(mtu = 1280), isActive = false)
        store.replaceAll(listOf(other, restored))
        advanceUntilIdle()
        vm.onSaveEdit()
        advanceUntilIdle()
        assertTrue(
            store.slots().first() == listOf(other, restored.copy(name = "Renamed")),
            "Retry must rename only the restored profile",
        )
        assertNull(vm.uiState.value.editDraft)
        assertNull(vm.uiState.value.errorMessageRes)
        assertNull(store.lastUpdateCall)
    }

    @Test
    fun competingReplacementBeforeReceiptKeepsDraftAndDoesNotReportSuccess() = runTest {
        val replacing = object : FakeWarpStore() {
            override suspend fun rename(id: String, name: String) {
                super.rename(id, name)
                val replacement = slots().first().single().copy(name = "Restored")
                replaceAll(listOf(replacement))
            }
        }
        val model = WarpEngineSettingsViewModel(replacing, auto, importer)
        try {
            val id = replacing.addSlot("Original", sampleConfig)
            val original = replacing.slots().first().single()
            advanceUntilIdle()
            model.onStartEdit(id)
            val draft = assertNotNull(model.uiState.value.editDraft).copy(name = "Renamed")
            model.onEditDraftChange(draft)
            model.onSaveEdit()
            advanceUntilIdle()
            assertTrue(
                replacing.slots().first().single() == original.copy(name = "Restored"),
                "Competing replacement must remain intact",
            )
            assertEquals(draft, model.uiState.value.editDraft)
            assertEquals(R.string.error_generic, model.uiState.value.errorMessageRes)
            assertNull(replacing.lastUpdateCall)
        } finally {
            model.viewModelScope.cancel()
        }
    }
}

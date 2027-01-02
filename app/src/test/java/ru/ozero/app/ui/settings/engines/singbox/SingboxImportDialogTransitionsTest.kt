package ru.ozero.app.ui.settings.engines.singbox

import io.mockk.coEvery
import io.mockk.coVerify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.CyberportalCatalog
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SingboxImportDialogTransitionsTest : SingboxSettingsRecoveryFixture() {
    @Test
    fun lateCatalogFailureDoesNotDamageManualDraftDuringDialogSwitch() = runTest(dispatcher) {
        val pending = CompletableDeferred<Unit>()
        coEvery { catalog.importCatalog() } coAnswers { withContext(NonCancellable) { pending.await() } }
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "Old", url = CyberportalCatalog.CATALOG_URL)
        vm.onAddGroupConfirm()
        runCurrent()
        vm.onAddGroupDialog(false)
        vm.onShowAddManualLinksDialog(true)
        vm.onManualLinksFieldChanged(input = "draft links", groupName = "Manual")
        pending.completeExceptionally(java.io.IOException("old request"))
        advanceUntilIdle()

        val current = vm.state.value
        assertTrue(current.showAddManualLinksDialog)
        assertEquals("draft links", current.manualLinksInput)
        assertEquals("Manual", current.manualLinksGroupName)
        assertFalse(current.showAddGroupDialog)
        assertNull(current.addGroupError)
        coVerify(exactly = 1) { catalog.importCatalog() }
    }

    @Test
    fun oldInvalidFileCannotReplaceSubscriptionDraftAfterManualDialogWasDismissed() = runTest(dispatcher) {
        val generation = vm.manualImport.fileDialogGeneration()
        vm.onShowAddManualLinksDialog(true)
        vm.onManualLinksFieldChanged(input = "draft links", groupName = "Manual")
        vm.onShowAddManualLinksDialog(false)
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "Current", url = "https://example.test/current")
        vm.onImportFromFile("invalid file", "old.txt", generation)
        advanceUntilIdle()

        val current = vm.state.value
        assertFalse(current.showAddManualLinksDialog)
        assertEquals("", current.manualLinksInput)
        assertEquals("", current.manualLinksGroupName)
        assertNull(current.manualLinksError)
        assertTrue(current.showAddGroupDialog)
        assertEquals("Current", current.addGroupName)
        assertEquals("https://example.test/current", current.addGroupUrl)
        assertNull(current.addGroupError)
    }
}

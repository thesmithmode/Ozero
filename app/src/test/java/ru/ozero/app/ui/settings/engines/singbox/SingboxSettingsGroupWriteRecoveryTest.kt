package ru.ozero.app.ui.settings.engines.singbox

import android.database.sqlite.SQLiteException
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SingboxSettingsGroupWriteRecoveryTest : SingboxSettingsRecoveryFixture() {
    @Test
    fun pendingRegularSubscriptionConfirmDoesNotInsertTwice() = runTest(dispatcher) {
        val pending = CompletableDeferred<Long>()
        coEvery { groups.getAll() } returns listOf(group)
        coEvery { groups.insert(any()) } coAnswers { pending.await() }
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "First", url = "https://example.test/first")
        vm.onAddGroupConfirm()
        runCurrent()
        assertTrue(vm.state.value.savingAddGroup)
        vm.onAddGroupConfirm()
        runCurrent()
        pending.complete(8L)
        advanceUntilIdle()

        coVerify(exactly = 1) { groups.insert(match { it.name == "First" }) }
        assertFalse(vm.state.value.showAddGroupDialog)
        assertFalse(vm.state.value.savingAddGroup)
    }

    @Test
    fun failedRegularSubscriptionWritePreservesDraftAndAllowsRetry() = runTest(dispatcher) {
        coEvery { groups.getAll() } returns listOf(group)
        coEvery { groups.insert(any()) } throws java.io.IOException("fixture")
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "Local", url = "https://example.test/local")
        vm.onAddGroupConfirm()
        advanceUntilIdle()

        assertTrue(vm.state.value.showAddGroupDialog)
        assertEquals("Local", vm.state.value.addGroupName)
        assertEquals("https://example.test/local", vm.state.value.addGroupUrl)
        assertEquals("storage", vm.state.value.addGroupError)
        assertFalse(vm.state.value.savingAddGroup)
        coEvery { groups.insert(any()) } returns 9L
        vm.onAddGroupConfirm()
        advanceUntilIdle()
        assertFalse(vm.state.value.showAddGroupDialog)
        assertNull(vm.state.value.addGroupError)
        coVerify(exactly = 2) { groups.insert(match { it.name == "Local" }) }
    }

    @Test
    fun newRegularSubscriptionWaitsUntilPreviousSaveFinishes() = runTest(dispatcher) {
        val first = CompletableDeferred<Long>()
        val second = CompletableDeferred<Long>()
        coEvery { groups.getAll() } returns listOf(group)
        coEvery { groups.insert(match { it.name == "First" }) } coAnswers { first.await() }
        coEvery { groups.insert(match { it.name == "Second" }) } coAnswers { second.await() }
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "First", url = "https://example.test/first")
        vm.onAddGroupConfirm()
        runCurrent()
        vm.onAddGroupDialog(false)
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "Second", url = "https://example.test/second")
        vm.onAddGroupConfirm()
        runCurrent()
        coVerify(exactly = 0) { groups.insert(match { it.name == "Second" }) }
        assertTrue(vm.state.value.savingAddGroup)
        first.complete(8L)
        advanceUntilIdle()

        assertTrue(vm.state.value.showAddGroupDialog)
        assertFalse(vm.state.value.savingAddGroup)
        assertEquals("Second", vm.state.value.addGroupName)
        vm.onAddGroupConfirm()
        runCurrent()
        assertTrue(vm.state.value.savingAddGroup)
        second.complete(9L)
        advanceUntilIdle()
        assertFalse(vm.state.value.showAddGroupDialog)
        assertFalse(vm.state.value.savingAddGroup)
        coVerify(exactly = 1) { groups.insert(match { it.name == "First" }) }
        coVerify(exactly = 1) { groups.insert(match { it.name == "Second" }) }
        coVerify(exactly = 0) { groups.delete(any()) }
    }

    @Test
    fun oldRegularSubscriptionFailureDoesNotAlterEditedDraft() = runTest(dispatcher) {
        val pending = CompletableDeferred<Long>()
        coEvery { groups.getAll() } returns listOf(group)
        coEvery { groups.insert(any()) } coAnswers { pending.await() }
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "First", url = "https://example.test/first")
        vm.onAddGroupConfirm()
        runCurrent()
        vm.onAddGroupFieldChanged(name = "Revised")
        pending.completeExceptionally(java.io.IOException("fixture"))
        advanceUntilIdle()

        assertTrue(vm.state.value.showAddGroupDialog)
        assertEquals("Revised", vm.state.value.addGroupName)
        assertFalse(vm.state.value.savingAddGroup)
        assertNull(vm.state.value.addGroupError)
        coEvery { groups.insert(any()) } returns 10L
        vm.onAddGroupConfirm()
        advanceUntilIdle()
        assertFalse(vm.state.value.showAddGroupDialog)
        coVerify(exactly = 1) { groups.insert(match { it.name == "Revised" }) }
    }

    @Test
    fun closedRegularSubscriptionFailureDoesNotReachReopenedDialog() = runTest(dispatcher) {
        val pending = CompletableDeferred<Long>()
        coEvery { groups.getAll() } returns listOf(group)
        coEvery { groups.insert(any()) } coAnswers { pending.await() }
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "First", url = "https://example.test/first")
        vm.onAddGroupConfirm()
        runCurrent()
        vm.onAddGroupDialog(false)
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "Second", url = "https://example.test/second")
        vm.onAddGroupConfirm()
        runCurrent()
        coVerify(exactly = 1) { groups.insert(any()) }
        pending.completeExceptionally(java.io.IOException("fixture"))
        advanceUntilIdle()

        assertTrue(vm.state.value.showAddGroupDialog)
        assertEquals("Second", vm.state.value.addGroupName)
        assertEquals("https://example.test/second", vm.state.value.addGroupUrl)
        assertNull(vm.state.value.addGroupError)
        assertFalse(vm.state.value.savingAddGroup)
    }

    @Test
    fun editedDraftCannotStartAnotherWriteWhilePreviousWriteIsPending() = runTest(dispatcher) {
        val pending = CompletableDeferred<Long>()
        coEvery { groups.getAll() } returns listOf(group)
        coEvery { groups.insert(any()) } coAnswers { pending.await() }
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "First", url = "https://example.test/first")
        vm.onAddGroupConfirm()
        runCurrent()
        vm.onAddGroupFieldChanged(name = "Revised")
        vm.onAddGroupConfirm()
        runCurrent()

        coVerify(exactly = 1) { groups.insert(any()) }
        assertTrue(vm.state.value.savingAddGroup)
        pending.complete(8L)
        advanceUntilIdle()
        assertTrue(vm.state.value.showAddGroupDialog)
        assertEquals("Revised", vm.state.value.addGroupName)
    }

    @Test
    fun unsupportedManualAndFileImportsNeverStartAWriteTransaction() = runTest(dispatcher) {
        val link = "vless://12345678-1234-1234-1234-123456789abc@example.org:443?type=kcp"
        coEvery { groups.getAll() } returns listOf(group)
        vm.onManualLinksFieldChanged(input = link)
        vm.onConfirmManualLinks()?.join()
        advanceUntilIdle()
        assertEquals("unsupported", vm.state.value.manualLinksError)
        assertEquals(link, vm.state.value.manualLinksInput)
        vm.onManualLinksFieldChanged(input = "")
        vm.onImportFromFile(link, null)
        advanceUntilIdle()
        assertEquals("unsupported", vm.state.value.manualLinksError)
        coVerify(exactly = 0) { groups.insert(any()) }
        coVerify(exactly = 0) { groups.delete(any()) }
        coVerify(exactly = 0) { groups.insertWithProfiles(any(), any()) }
        coVerify(exactly = 0) { profiles.insertAll(any()) }
    }

    @Test
    fun failedTransactionPreservesTheDraftAndADoubleTapDoesNotStartASecondSave() = runTest(dispatcher) {
        val link = "trojan://fixture@profile.invalid:443#Saved"
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { groups.getAll() } returns listOf(group)
        val failure = mockk<SQLiteException>(relaxed = true)
        coEvery { groups.insertWithProfiles(any(), any()) } coAnswers {
            entered.complete(Unit)
            release.await()
            throw failure
        }
        vm.onShowAddManualLinksDialog(true)
        vm.onManualLinksFieldChanged(input = link, groupName = "Home")
        val first = requireNotNull(vm.onConfirmManualLinks())
        entered.await()
        runCurrent()
        assertTrue(vm.state.value.savingManualLinks)
        vm.onShowAddManualLinksDialog(true)
        assertTrue(vm.state.value.showAddManualLinksDialog)
        assertTrue(vm.state.value.savingManualLinks)
        assertEquals(link, vm.state.value.manualLinksInput)
        assertEquals("Home", vm.state.value.manualLinksGroupName)
        assertTrue(first === vm.onConfirmManualLinks())
        release.complete(Unit)
        first.join()
        advanceUntilIdle()
        assertEquals("storage", vm.state.value.manualLinksError)
        assertEquals(link, vm.state.value.manualLinksInput)
        assertEquals("Home", vm.state.value.manualLinksGroupName)
        assertTrue(vm.state.value.showAddManualLinksDialog)
        coVerify(exactly = 1) { groups.insertWithProfiles(any(), any()) }
        coEvery { groups.insertWithProfiles(any(), any()) } returns Unit
        vm.onConfirmManualLinks()?.join()
        advanceUntilIdle()
        assertTrue(!vm.state.value.showAddManualLinksDialog)
        assertTrue(!vm.state.value.savingManualLinks)
        assertNull(vm.state.value.manualLinksError)
        coVerify(exactly = 2) { groups.insertWithProfiles(any(), any()) }
    }

    @Test
    fun failedRollbackFromDismissedManualDraftDoesNotReachReopenedDialog() = runTest(dispatcher) {
        val entered = CompletableDeferred<Unit>()
        val failure = mockk<SQLiteException>(relaxed = true)
        coEvery { groups.getAll() } returns emptyList()
        coEvery { groups.insertWithProfiles(any(), any()) } coAnswers {
            entered.complete(Unit)
            try {
                awaitCancellation()
            } catch (_: CancellationException) {
                // The cancelled transaction reports its rollback failure to the caller.
                throw failure
            }
        }
        vm.onShowAddManualLinksDialog(true)
        vm.onManualLinksFieldChanged(input = "trojan://fixture@profile.invalid:443#Local")
        val operation = requireNotNull(vm.onConfirmManualLinks())
        entered.await()

        vm.onShowAddManualLinksDialog(false)
        vm.onShowAddManualLinksDialog(true)
        operation.join()
        advanceUntilIdle()

        assertTrue(vm.state.value.showAddManualLinksDialog)
        assertFalse(vm.state.value.savingManualLinks)
        assertEquals("", vm.state.value.manualLinksInput)
        assertNull(vm.state.value.manualLinksError)
    }

    @Test
    fun oldManualTransactionCompletionCannotCloseReopenedDialog() = runTest(dispatcher) {
        val entered = CompletableDeferred<Unit>()
        lateinit var finishWrite: () -> Unit
        coEvery { groups.getAll() } returns emptyList()
        coEvery { groups.insertWithProfiles(any(), any()) } coAnswers {
            suspendCoroutine<Unit> { continuation ->
                finishWrite = { continuation.resume(Unit) }
                entered.complete(Unit)
            }
        }
        vm.onShowAddManualLinksDialog(true)
        vm.onManualLinksFieldChanged(input = "trojan://fixture@profile.invalid:443#Local")
        val operation = requireNotNull(vm.onConfirmManualLinks())
        entered.await()

        vm.onShowAddManualLinksDialog(false)
        vm.onShowAddManualLinksDialog(true)
        finishWrite()
        operation.join()
        advanceUntilIdle()

        assertTrue(vm.state.value.showAddManualLinksDialog)
        assertFalse(vm.state.value.savingManualLinks)
        assertEquals("", vm.state.value.manualLinksInput)
        assertNull(vm.state.value.manualLinksError)
        coVerify(exactly = 1) { groups.insertWithProfiles(any(), any()) }
    }

    @Test
    fun dismissingTheDraftCancelsAnUnfinishedTransaction() = runTest(dispatcher) {
        val entered = CompletableDeferred<Unit>()
        coEvery { groups.getAll() } returns emptyList()
        coEvery { groups.insertWithProfiles(any(), any()) } coAnswers {
            entered.complete(Unit)
            awaitCancellation()
        }
        vm.onShowAddManualLinksDialog(true)
        vm.onManualLinksFieldChanged(input = "trojan://fixture@profile.invalid:443#Local")
        val operation = requireNotNull(vm.onConfirmManualLinks())
        entered.await()
        vm.onShowAddManualLinksDialog(false)
        operation.join()
        advanceUntilIdle()
        assertTrue(operation.isCancelled)
        assertTrue(!vm.state.value.savingManualLinks)
        assertEquals("", vm.state.value.manualLinksInput)
        assertNull(vm.state.value.manualLinksError)
    }
}

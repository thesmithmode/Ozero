package ru.ozero.app.ui.strategy

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class StrategyDomainListPersistenceTest : StrategyViewModelFixture() {
    @Test
    fun `manual domain save failure retains verified row and explicit retry commits`() = runTest(dispatcher) {
        val directory = Files.createTempDirectory("domain-edit-fixture")
        val realStore = FileDomainListStore(directory.toFile())
        val vm = newVm(domainListStore = realStore)
        try {
            advanceUntilIdle()
            val file = directory.resolve("domain_lists.json")
            val before = Files.readAllBytes(file)
            val visible = vm.domainLists.value
            assertTrue(visible.single().isActive)
            assumeTrue(Files.getFileAttributeView(file, PosixFileAttributeView::class.java) != null)
            val parentMode = Files.getPosixFilePermissions(directory)
            val fileMode = Files.getPosixFilePermissions(file)
            try {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("r--------"))
                Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-x------"))
                assumeFalse(Files.isWritable(file))
                assumeFalse(Files.isWritable(directory))
                vm.onToggleDomainList("test")
                advanceUntilIdle()
                assertEquals(DomainListFailure.Write, vm.domainListFailure.value?.kind)
                assertEquals(visible, vm.domainLists.value)
                assertTrue(before.contentEquals(Files.readAllBytes(file)))
            } finally {
                Files.setPosixFilePermissions(directory, parentMode)
                Files.setPosixFilePermissions(file, fileMode)
            }
            vm.onDomainListErrorDismiss(requireNotNull(vm.domainListFailure.value).id)
            vm.onToggleDomainList("test")
            advanceUntilIdle()
            assertFalse(vm.domainLists.value.single().isActive)
            assertEquals(vm.domainLists.value, realStore.loadForBackup())
            assertNull(vm.domainListFailure.value)
        } finally {
            vm.viewModelScope.cancel()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `manual add after malformed domain startup never replaces existing bytes`() = runTest(dispatcher) {
        val directory = Files.createTempDirectory("domain-malformed-fixture")
        val file = directory.resolve("domain_lists.json")
        val before = "{malformed local lists}".toByteArray(Charsets.UTF_8)
        Files.write(file, before)
        val vm = newVm(domainListStore = FileDomainListStore(directory.toFile()))
        try {
            advanceUntilIdle()
            assertEquals(DomainListFailure.Read, vm.domainListFailure.value?.kind)
            assertTrue(vm.domainLists.value.isEmpty())
            vm.onDomainListErrorDismiss(requireNotNull(vm.domainListFailure.value).id)
            vm.onAddDomainList("Added", listOf("local.invalid"))
            advanceUntilIdle()
            assertEquals(DomainListFailure.Write, vm.domainListFailure.value?.kind)
            assertTrue(vm.domainLists.value.isEmpty())
            assertTrue(before.contentEquals(Files.readAllBytes(file)))
        } finally {
            vm.viewModelScope.cancel()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `direct invalid callback refuses raw mutation without draft validation`() = runTest(dispatcher) {
        val directory = Files.createTempDirectory("domain-invalid-fixture")
        val realStore = FileDomainListStore(directory.toFile())
        val vm = newVm(domainListStore = realStore)
        try {
            advanceUntilIdle()
            val file = directory.resolve("domain_lists.json")
            val before = Files.readAllBytes(file)
            val visible = vm.domainLists.value
            vm.onAddDomainList("Invalid", listOf("local.invalid", "not a host"))
            advanceUntilIdle()
            assertEquals(DomainListFailure.InvalidDomain, vm.domainListFailure.value?.kind)
            assertEquals(visible, vm.domainLists.value)
            assertTrue(before.contentEquals(Files.readAllBytes(file)))
            vm.onDomainListErrorDismiss(requireNotNull(vm.domainListFailure.value).id)
            vm.onAddDomainList("Corrected", listOf("local.invalid"))
            advanceUntilIdle()
            assertEquals(listOf("Test", "Corrected"), vm.domainLists.value.map(DomainList::name))
            assertEquals(vm.domainLists.value, realStore.loadForBackup())
            assertNull(vm.domainListFailure.value)
        } finally {
            vm.viewModelScope.cancel()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `two admitted domain adds wait for initial Main publication and both persist`() = runTest(dispatcher) {
        val directory = Files.createTempDirectory("domain-queue-fixture")
        val realStore = FileDomainListStore(directory.toFile())
        val vm = newVm(domainListStore = realStore)
        val io = DomainListStepDispatcher()
        try {
            vm.ioDispatcher = io
            runCurrent()
            // Initial results and asset reads precede the ordinary domain load.
            repeat(2) {
                assertEquals(1, io.pending)
                io.runNext()
                runCurrent()
            }
            assertEquals(1, io.pending)
            io.runNext()
            assertTrue(vm.domainLists.value.isEmpty())
            vm.onAddDomainList("First", listOf("first.invalid"))
            vm.onAddDomainList("Second", listOf("second.invalid"))
            assertEquals(0, io.pending)
            runCurrent()
            // The remaining unrelated initialization reads may interleave with
            // the local domain queue. Step all receipts without starting a scan.
            repeat(12) {
                if (io.pending > 0) io.runNext()
                runCurrent()
            }
            assertEquals(0, io.pending)
            assertEquals(listOf("Test", "First", "Second"), vm.domainLists.value.map(DomainList::name))
            assertEquals(vm.domainLists.value, realStore.loadForBackup())
            assertNull(vm.domainListFailure.value)
        } finally {
            vm.viewModelScope.cancel()
            repeat(12) {
                if (io.pending > 0) io.runNext()
                runCurrent()
            }
            directory.toFile().deleteRecursively()
        }
    }
}

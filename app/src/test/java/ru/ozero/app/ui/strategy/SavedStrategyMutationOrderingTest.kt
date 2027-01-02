package ru.ozero.app.ui.strategy

import ru.ozero.app.ui.strategy.SavedStrategyEditIntent as EditIntent
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.commonnet.NetworkProfile
import ru.ozero.commonnet.NetworkProfileDetector
import ru.ozero.enginebyedpi.strategy.DefaultEvolutionResourcesProvider
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class SavedStrategyMutationOrderingTest : StrategyViewModelFixture() {
    @TempDir
    lateinit var root: Path

    @Test
    fun `pin of another row stays visible after late earlier edit receipt`() = runTest(dispatcher) {
        exercise(overlap = true)
    }

    @Test
    fun `sequential edit and pin are a healthy control`() = runTest(dispatcher) {
        exercise(overlap = false)
    }

    @Test
    fun `delete stays visible after late earlier edit receipt`() = runTest(dispatcher) {
        exercise(overlap = true, delete = true)
    }

    private suspend fun TestScope.exercise(overlap: Boolean, delete: Boolean = false) {
        val fileRoot = Files.createDirectory(root.resolve("metadata"))
        val disk = FileSavedStrategyStore(fileRoot.toFile())
        val first = SavedStrategy("first", "local text A", name = "First title", addedAt = 1)
        val second = SavedStrategy("second", "local text B", name = "Second title", addedAt = 2)
        val edited = first.copy(name = "Updated title", command = "new local text A")
        val both = (if (delete) listOf(edited) else listOf(edited, second.copy(isPinned = true))).associateBy { it.id }
        disk.save(listOf(first, second))
        val boundary = PausedReceiptStore(disk)
        val vm = createModel(boundary)
        advanceUntilIdle()
        assertEquals(listOf(first, second).associateBy { it.id }, vm.savedStrategies.value.associateBy { it.id })
        val receipts = mutableListOf<Boolean>()
        val pool = Executors.newFixedThreadPool(2)
        pool.asCoroutineDispatcher().use { worker ->
            vm.ioDispatcher = worker
            try {
                vm.onEdit(SavedStrategyEdit(first.id, edited.name.orEmpty(), edited.command, EditIntent.FULL)) {
                    receipts += it
                }
                runCurrent()
                assertTrue(
                    boundary.firstCommitted.await(4, TimeUnit.SECONDS),
                    "first actual file commit never returned",
                )
                // We hold only a post-return receipt; FileSavedStrategyStore's owning write has completed.
                assertEquals(edited, disk.load().single { it.id == first.id })
                assertFalse(disk.load().single { it.id == second.id }.isPinned)
                if (overlap) exerciseOverlap(vm, second.id, delete, pool, receipts)
                boundary.releaseFirst.countDown()
                awaitReal("first edit receipt returned to Main") { receipts.isNotEmpty() }
                assertEquals(listOf(true), receipts)
                if (!overlap) {
                    vm.onPinSaved(second.id, true)
                    runCurrent()
                }
                assertTrue(boundary.secondCommitted.await(4, TimeUnit.SECONDS), "pin file commit never returned")
                fence(pool, 2)
                runCurrent()
                assertEquals(2, boundary.calls.get())
                assertEquals(both, FileSavedStrategyStore(fileRoot.toFile()).load().associateBy { it.id })
                // Desired stable owner state after both accepted actions, not a transient in-flight observation.
                assertEquals(
                    both, vm.savedStrategies.value.associateBy { it.id },
                    "UI list must agree with durable pin after both actions",
                )
            } finally {
                boundary.releaseFirst.countDown()
            }
        }
    }

    private fun TestScope.exerciseOverlap(
        vm: StrategyTestViewModel,
        secondId: String,
        delete: Boolean,
        pool: ExecutorService,
        receipts: List<Boolean>,
    ) {
        // An actual UI Cancel dismisses editState only; then Pin is an ordinary enabled card action.
        if (delete) vm.onDeleteSaved(secondId) else vm.onPinSaved(secondId, true)
        runCurrent()
        // One worker is blocked after the first commit. Drain any independently dispatched pin.
        // A correctly ordered pin may instead be waiting for the editor's owner.
        fence(pool, 1)
        assertTrue(receipts.isEmpty())
    }

    private fun fence(pool: ExecutorService, workers: Int) {
        val arrived = CountDownLatch(workers)
        val release = CountDownLatch(1)
        try {
            repeat(workers) {
                pool.execute {
                    arrived.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }
            assertTrue(arrived.await(4, TimeUnit.SECONDS), "worker queue did not drain")
        } finally {
            release.countDown()
        }
    }

    private fun TestScope.awaitReal(stage: String, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        while (!predicate() && System.nanoTime() < deadline) {
            runCurrent()
            Thread.sleep(2)
        }
        runCurrent()
        assertTrue(predicate(), stage)
    }

    private fun createModel(saved: SavedStrategyStore): StrategyTestViewModel = StrategyTestViewModel(
        context = mockk(relaxed = true), repository = repo, assetSource = assets, resultsStore = store,
        settingsStore = settingsStore,
        domainListManager = DomainListManager(
            domainStore, listOf(DomainList("test", "Test", listOf("a.example"), true, true)),
        ),
        savedStrategyStore = saved, byeDpiEngine = engine, probeFactory = { _, _ -> probe },
        tunnelController = tunnel,
        evolutionResources = DefaultEvolutionResourcesProvider(
            Files.createDirectory(root.resolve("resources")).toFile(),
        ),
        networkProfileDetector = object : NetworkProfileDetector {
            override fun current(): NetworkProfile = NetworkProfile.NONE
        },
        usageHistoryStore = usageStore,
    ).also { it.ioDispatcher = dispatcher }

    private class PausedReceiptStore(private val disk: FileSavedStrategyStore) : SavedStrategyStore by disk {
        val calls = AtomicInteger()
        val firstCommitted = CountDownLatch(1)
        val secondCommitted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)

        override fun update(transform: (List<SavedStrategy>) -> List<SavedStrategy>): List<SavedStrategy> {
            val first = calls.incrementAndGet() == 1
            val committed = disk.update(transform)
            if (first) {
                firstCommitted.countDown()
                check(releaseFirst.await(12, TimeUnit.SECONDS)) { "test did not release completed file receipt" }
            } else {
                secondCommitted.countDown()
            }
            return committed
        }
    }
}

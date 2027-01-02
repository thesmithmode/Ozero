package ru.ozero.app.ui.strategy

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.ArrayDeque
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext

/** Steps IO completion separately from publication on the actual coroutine test Main dispatcher. */
internal class DomainListStepDispatcher : CoroutineDispatcher() {
    private val tasks = ArrayDeque<Runnable>()
    val pending: Int get() = tasks.size

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        tasks.addLast(block)
    }

    fun runNext() {
        tasks.removeFirst().run()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class DomainListStateOwnerTest {
    @TempDir
    lateinit var directory: Path

    private val row = DomainList("fixture", "Local", listOf("example.invalid"))
    private val file: Path get() = directory.resolve("domain_lists.json")
    private val store: FileDomainListStore get() = FileDomainListStore(directory.toFile())

    @Test
    fun `scope edit is admitted immediately and publishes only after IO receipt returns`() = runTest {
        val actualStore = store
        actualStore.save(listOf(row))
        val manager = DomainListManager(actualStore, emptyList())
        val owner = DomainListStateOwner(manager)
        owner.load(StandardTestDispatcher(testScheduler))
        val io = DomainListStepDispatcher()

        val edit = owner.edit(this, io) { manager.toggle(it, row.id) }

        assertTrue(edit.isActive)
        assertEquals(1, io.pending)
        assertEquals(listOf(row), owner.lists.value)
        io.runNext()
        assertEquals(listOf(row.copy(isActive = false)), actualStore.loadForBackup())
        assertEquals(listOf(row), owner.lists.value)
        runCurrent()
        edit.join()
        assertEquals(listOf(row.copy(isActive = false)), owner.lists.value)
        assertNull(owner.failure.value)
    }

    @Test
    fun `late initial read and successive mutations retain ownership until Main receipt`() = runTest {
        val store = store
        store.save(listOf(row))
        val manager = DomainListManager(store, emptyList())
        val owner = DomainListStateOwner(manager)
        val io = DomainListStepDispatcher()
        val load = launch(start = CoroutineStart.UNDISPATCHED) { owner.load(io) }
        assertEquals(1, io.pending)
        io.runNext()
        assertEquals(emptyList<DomainList>(), owner.lists.value)

        val toggle = launch(start = CoroutineStart.UNDISPATCHED) {
            owner.edit(io) { manager.toggle(it, row.id) }
        }
        val add = launch(start = CoroutineStart.UNDISPATCHED) {
            owner.edit(io) { manager.addCustom(it, "Added", listOf("local.invalid")) }
        }
        // The initial disk read has completed, but only Main may publish and
        // release the owner. Neither admitted mutation has entered IO.
        assertEquals(0, io.pending)
        runCurrent()
        assertEquals(listOf(row), owner.lists.value)
        assertEquals(1, io.pending)
        io.runNext()
        assertEquals(listOf(row), owner.lists.value)
        assertEquals(listOf(row.copy(isActive = false)), store.loadForBackup())
        assertEquals(0, io.pending)
        runCurrent()
        assertEquals(listOf(row.copy(isActive = false)), owner.lists.value)
        assertEquals(1, io.pending)
        io.runNext()
        runCurrent()
        load.join()
        toggle.join()
        add.join()
        assertEquals(listOf("Local", "Added"), owner.lists.value.map(DomainList::name))
        assertFalse(owner.lists.value.first().isActive)
        assertEquals(owner.lists.value, store.loadForBackup())
        assertNull(owner.failure.value)
    }

    @Test
    fun `manual edit admitted before startup reads current persisted rows and later load cannot undo it`() = runTest {
        val store = store
        store.save(listOf(row))
        val manager = DomainListManager(store, emptyList())
        val owner = DomainListStateOwner(manager)
        val io = DomainListStepDispatcher()
        val edit = launch(start = CoroutineStart.UNDISPATCHED) {
            owner.edit(io) { manager.addCustom(it, "Added", listOf("local.invalid")) }
        }
        val load = launch(start = CoroutineStart.UNDISPATCHED) { owner.load(io) }
        assertEquals(1, io.pending)
        io.runNext()
        runCurrent()
        val committed = owner.lists.value
        assertEquals(listOf("Local", "Added"), committed.map(DomainList::name))
        assertEquals(1, io.pending)
        io.runNext()
        runCurrent()
        edit.join()
        load.join()
        assertEquals(committed, owner.lists.value)
        assertEquals(committed, store.loadForBackup())
    }

    @Test
    fun `actual permission failure retains verified state and successful explicit retry commits`() = runTest {
        val store = store
        store.save(listOf(row))
        val manager = DomainListManager(store, emptyList())
        val owner = DomainListStateOwner(manager)
        val io = StandardTestDispatcher(testScheduler)
        owner.load(io)
        val before = Files.readAllBytes(file)
        assumeTrue(Files.getFileAttributeView(file, PosixFileAttributeView::class.java) != null)
        val original = Files.getPosixFilePermissions(file)
        val parentOriginal = Files.getPosixFilePermissions(directory)
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("r--------"))
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-x------"))
            assumeFalse(Files.isWritable(file))
            assumeFalse(Files.isWritable(directory))
            owner.edit(io) { manager.toggle(it, row.id) }
            assertEquals(DomainListFailure.Write, owner.failure.value?.kind)
            assertEquals(listOf(row), owner.lists.value)
            assertArrayEquals(before, Files.readAllBytes(file))
        } finally {
            Files.setPosixFilePermissions(directory, parentOriginal)
            Files.setPosixFilePermissions(file, original)
        }
        owner.dismissFailure(requireNotNull(owner.failure.value).id)
        owner.edit(io) { manager.toggle(it, row.id) }
        assertEquals(listOf(row.copy(isActive = false)), owner.lists.value)
        assertEquals(owner.lists.value, store.loadForBackup())
        assertNull(owner.failure.value)
    }

    @Test
    fun `malformed startup and subsequent manual edit never replace raw data`() = runTest {
        val raw = "{malformed local lists}".toByteArray(Charsets.UTF_8)
        Files.write(file, raw)
        val store = store
        val manager = DomainListManager(store, emptyList())
        val owner = DomainListStateOwner(manager)
        val io = StandardTestDispatcher(testScheduler)
        owner.load(io)
        assertEquals(DomainListFailure.Read, owner.failure.value?.kind)
        assertEquals(emptyList<DomainList>(), owner.lists.value)
        owner.dismissFailure(requireNotNull(owner.failure.value).id)
        owner.edit(io) { manager.addCustom(it, "Added", listOf("local.invalid")) }
        assertEquals(DomainListFailure.Write, owner.failure.value?.kind)
        assertEquals(emptyList<DomainList>(), owner.lists.value)
        assertArrayEquals(raw, Files.readAllBytes(file))
    }

    @Test
    fun `invalid new input reports validation failure without replacing verified row`() = runTest {
        val store = store
        store.save(listOf(row))
        val manager = DomainListManager(store, emptyList())
        val owner = DomainListStateOwner(manager)
        val io = StandardTestDispatcher(testScheduler)
        owner.load(io)
        val before = Files.readAllBytes(file)
        owner.edit(io) { manager.addCustom(it, "Invalid", listOf("not a host")) }
        assertEquals(DomainListFailure.InvalidDomain, owner.failure.value?.kind)
        assertEquals(listOf(row), owner.lists.value)
        assertArrayEquals(before, Files.readAllBytes(file))
        assertEquals(listOf(row), store.loadForBackup())
    }

    @Test
    fun `uncertain postpublication result reloads committed row without replaying add`() = runTest {
        val actual = store
        actual.save(listOf(row))
        var attempts = 0
        val uncertain = object : DomainListStore by actual {
            override fun update(transform: (List<DomainList>) -> List<DomainList>): List<DomainList> {
                attempts++
                actual.update(transform)
                throw IOException("Synthetic receipt failure")
            }
        }
        val manager = DomainListManager(uncertain, emptyList())
        val owner = DomainListStateOwner(manager)
        val io = StandardTestDispatcher(testScheduler)
        owner.load(io)
        owner.edit(io) { manager.addCustom(it, "Added", listOf("local.invalid")) }
        assertEquals(1, attempts)
        assertEquals(DomainListFailure.Write, owner.failure.value?.kind)
        assertEquals(listOf("Local", "Added"), owner.lists.value.map(DomainList::name))
        assertEquals(owner.lists.value, actual.loadForBackup())
    }

    @Test
    fun `uncertain postpublication and unreadable receipt retain prior view until fresh read`() = runTest {
        val actual = store
        actual.save(listOf(row))
        var attempts = 0
        val uncertain = object : DomainListStore by actual {
            override fun update(transform: (List<DomainList>) -> List<DomainList>): List<DomainList> {
                attempts++
                actual.update(transform)
                throw IOException("Synthetic receipt failure")
            }

            override fun readCommitted(): List<DomainList>? = throw IOException("Synthetic read failure")
        }
        val manager = DomainListManager(uncertain, emptyList())
        val owner = DomainListStateOwner(manager)
        val io = StandardTestDispatcher(testScheduler)
        owner.load(io)
        owner.edit(io) { manager.addCustom(it, "Added", listOf("local.invalid")) }
        assertEquals(1, attempts)
        assertEquals(DomainListFailure.Write, owner.failure.value?.kind)
        assertEquals(listOf(row), owner.lists.value)
        assertEquals(listOf("Local", "Added"), actual.loadForBackup().map(DomainList::name))
        owner.load(io)
        assertEquals(actual.loadForBackup(), owner.lists.value)
        assertEquals(1, attempts)
    }

    @Test
    fun `actual cancellation after disk commit before Main receipt propagates and never replays add`() = runTest {
        val store = store
        store.save(listOf(row))
        val manager = DomainListManager(store, emptyList())
        val owner = DomainListStateOwner(manager)
        owner.load(StandardTestDispatcher(testScheduler))
        val io = DomainListStepDispatcher()
        val edit = launch(start = CoroutineStart.UNDISPATCHED) {
            owner.edit(io) { manager.addCustom(it, "Added", listOf("local.invalid")) }
        }
        io.runNext()
        assertEquals(listOf("Local", "Added"), store.loadForBackup().map(DomainList::name))
        assertEquals(listOf(row), owner.lists.value)
        edit.cancelAndJoin()
        assertTrue(edit.isCancelled)
        assertNull(owner.failure.value)
        assertEquals(listOf(row), owner.lists.value)
        owner.load(StandardTestDispatcher(testScheduler))
        assertEquals(store.loadForBackup(), owner.lists.value)
        assertEquals(2, owner.lists.value.size)
    }

    @Test
    fun `stale acknowledgement cannot clear a newer different domain failure`() = runTest {
        val raw = "{malformed local lists}".toByteArray(Charsets.UTF_8)
        Files.write(file, raw)
        val manager = DomainListManager(store, emptyList())
        val owner = DomainListStateOwner(manager)
        val io = StandardTestDispatcher(testScheduler)
        owner.load(io)
        val previous = requireNotNull(owner.failure.value)
        assertEquals(DomainListFailure.Read, previous.kind)

        owner.edit(io) { manager.addCustom(it, "Added", listOf("local.invalid")) }
        val current = requireNotNull(owner.failure.value)
        assertEquals(DomainListFailure.Write, current.kind)
        assertTrue(current.id > previous.id)

        owner.dismissFailure(previous.id)
        assertEquals(current, owner.failure.value)
        assertArrayEquals(raw, Files.readAllBytes(file))
        owner.dismissFailure(current.id)
        assertNull(owner.failure.value)
    }

    @Test
    fun `repeated same kind domain failures have distinct acknowledgements`() = runTest {
        val store = store
        store.save(listOf(row))
        val before = Files.readAllBytes(file)
        val manager = DomainListManager(store, emptyList())
        val owner = DomainListStateOwner(manager)
        val io = StandardTestDispatcher(testScheduler)
        owner.load(io)

        owner.edit(io) { manager.addCustom(it, "First", listOf("not a host")) }
        val first = requireNotNull(owner.failure.value)
        owner.edit(io) { manager.addCustom(it, "Second", listOf("not a host")) }
        val second = requireNotNull(owner.failure.value)
        assertEquals(DomainListFailure.InvalidDomain, first.kind)
        assertEquals(first.kind, second.kind)
        assertTrue(second.id > first.id)

        owner.dismissFailure(first.id)
        assertEquals(second, owner.failure.value)
        assertEquals(listOf(row), owner.lists.value)
        assertArrayEquals(before, Files.readAllBytes(file))
        owner.dismissFailure(second.id)
        assertNull(owner.failure.value)
    }

    @Test
    fun `duplicate dismissal of an acknowledged domain failure leaves later failures owned`() = runTest {
        val actual = store
        actual.save(listOf(row))
        val before = Files.readAllBytes(file)
        val manager = DomainListManager(actual, emptyList())
        val owner = DomainListStateOwner(manager)
        val io = StandardTestDispatcher(testScheduler)
        owner.load(io)

        owner.edit(io) { manager.addCustom(it, "First", listOf("not a host")) }
        val first = requireNotNull(owner.failure.value)
        owner.dismissFailure(first.id)
        assertNull(owner.failure.value)
        owner.dismissFailure(first.id)
        assertNull(owner.failure.value)

        owner.edit(io) { manager.addCustom(it, "Second", listOf("not a host")) }
        val second = requireNotNull(owner.failure.value)
        assertEquals(DomainListFailure.InvalidDomain, second.kind)
        assertTrue(second.id > first.id)
        owner.dismissFailure(first.id)
        assertEquals(second, owner.failure.value)
        assertEquals(listOf(row), owner.lists.value)
        assertArrayEquals(before, Files.readAllBytes(file))
    }

    @Test
    fun `load and edit actual store run on injected IO executor rather than admitting thread`() = runTest {
        val actual = store
        actual.save(listOf(row))
        val threads = mutableListOf<String>()
        val recorded = object : DomainListStore by actual {
            override fun loadOrSeed(defaults: List<DomainList>): DomainListStore.ManagedLoad {
                threads += Thread.currentThread().name
                return actual.loadOrSeed(defaults)
            }

            override fun update(transform: (List<DomainList>) -> List<DomainList>): List<DomainList> {
                threads += Thread.currentThread().name
                return actual.update(transform)
            }
        }
        val manager = DomainListManager(recorded, emptyList())
        val owner = DomainListStateOwner(manager)
        val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "local-domain-test-io") }
        executor.asCoroutineDispatcher().use { io ->
            owner.load(io)
            owner.edit(io) { manager.toggle(it, row.id) }
        }
        assertEquals(listOf("local-domain-test-io", "local-domain-test-io"), threads)
        assertEquals(actual.loadForBackup(), owner.lists.value)
    }
}

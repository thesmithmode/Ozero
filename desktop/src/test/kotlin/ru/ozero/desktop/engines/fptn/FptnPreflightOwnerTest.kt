package ru.ozero.desktop.engines.fptn

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FptnPreflightOwnerTest {
    @Test
    fun `cancel retires every child and failed cleanup remains retryable`() {
        val removed = mutableListOf<Path>()
        var fail = true
        val owner = FptnPreflightOwner(removeWorkspace = { path ->
            if (path == Path.of("first") && fail) throw IllegalStateException("cleanup")
            removed.add(path)
        }, terminate = { it.destroyForcibly() })
        val first = Child()
        val second = Child()
        owner.launch(Path.of("first")) { first }
        owner.launch(Path.of("second")) { second }
        owner.cancel()
        assertFalse(first.isAlive)
        assertFalse(second.isAlive)
        assertThrows(IllegalStateException::class.java) { owner.retireAll() }
        assertEquals(listOf(Path.of("second")), removed)
        assertTrue(owner.hasPending())
        assertThrows(IllegalStateException::class.java) { owner.reset() }
        fail = false
        owner.retireAll()
        assertFalse(owner.hasPending())
        owner.reset()
    }

    @Test
    fun `transfer keeps winner alive and cancellation prevents late launch`() {
        val removed = mutableListOf<Path>()
        val owner = FptnPreflightOwner(removeWorkspace = { removed.add(it) }, terminate = { it.destroyForcibly() })
        val winner = Child()
        val loser = Child()
        owner.launch(Path.of("winner")) { winner }
        owner.launch(Path.of("loser")) { loser }
        owner.transfer(winner)
        owner.cancel()
        assertThrows(CancellationException::class.java) { owner.launch(Path.of("late")) { Child() } }
        owner.retireAll()
        assertTrue(winner.isAlive)
        assertFalse(loser.isAlive)
        assertEquals(listOf(Path.of("loser"), Path.of("late")), removed)
    }

    @Test
    fun `retiring a batch keeps winner owned and retains failed loser for retry`() {
        var fail = true
        val removed = mutableListOf<Path>()
        val owner = FptnPreflightOwner(removeWorkspace = { path ->
            if (path == Path.of("loser") && fail) error("cleanup")
            removed.add(path)
        }, terminate = { it.destroyForcibly() })
        val winner = Child()
        val loser = Child()
        owner.launch(Path.of("winner")) { winner }
        owner.launch(Path.of("loser")) { loser }
        assertThrows(IllegalStateException::class.java) { owner.retireExcept(winner) }
        assertTrue(owner.hasPending())
        assertTrue(winner.isAlive)
        fail = false
        owner.retireExcept(winner)
        assertEquals(listOf(Path.of("loser")), removed)
        owner.transfer(winner)
        assertFalse(owner.hasPending())
    }

    @Test
    fun `failed launch keeps workspace owned until cleanup`() {
        val owner = FptnPreflightOwner(removeWorkspace = {})
        assertThrows(IllegalStateException::class.java) {
            owner.launch(Path.of("staged")) { error("launch") }
        }
        assertTrue(owner.hasPending())
        owner.retireAll()
        assertFalse(owner.hasPending())
    }

    @Test
    fun `cancellation does not wait for blocked launch and closes late child`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val child = Child()
        val owner = FptnPreflightOwner(removeWorkspace = {}, terminate = { it.destroyForcibly() })
        val executor = Executors.newFixedThreadPool(2)
        try {
            val launch = executor.submit {
                assertThrows(CancellationException::class.java) {
                    owner.launch(Path.of("blocked")) {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        child
                    }
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            executor.submit { owner.cancel() }.get(2, TimeUnit.SECONDS)
            release.countDown()
            launch.get(5, TimeUnit.SECONDS)
            owner.retireAll()
            assertFalse(child.isAlive)
            assertFalse(owner.hasPending())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    private class Child : Process() {
        @Volatile private var alive = true
        override fun isAlive() = alive
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = 0
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive
        override fun exitValue(): Int = 0
        override fun destroy() {
            alive = false
        }
        override fun destroyForcibly(): Process {
            alive = false
            return this
        }
    }
}

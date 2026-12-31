package ru.ozero.singboxcore

import java.lang.reflect.Field
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.PersistentLogger
import ru.ozero.enginescore.PersistentLoggers
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LibsingboxgojniConcurrentLoadTest {
    private var previousLogger: PersistentLogger? = null

    @BeforeEach
    fun resetState() {
        previousLogger = PersistentLoggers.instance
        field("loadAttempted").setBoolean(Libsingboxgojni, false)
        field("libraryLoaded").setBoolean(Libsingboxgojni, false)
        field("loadError").set(Libsingboxgojni, null)
    }

    @AfterEach
    fun restoreState() {
        PersistentLoggers.instance = previousLogger
        field("loadAttempted").setBoolean(Libsingboxgojni, false)
        field("libraryLoaded").setBoolean(Libsingboxgojni, false)
        field("loadError").set(Libsingboxgojni, null)
    }

    @Test
    fun `concurrent callers that pass the first guard trigger one load attempt`() {
        val logCalls = AtomicInteger()
        PersistentLoggers.instance = object : PersistentLogger {
            override fun trace(tag: String, msg: String) = Unit
            override fun debug(tag: String, msg: String) = Unit
            override fun info(tag: String, msg: String) {
                logCalls.incrementAndGet()
            }
            override fun warn(tag: String, msg: String, t: Throwable?) = Unit
            override fun error(tag: String, msg: String, t: Throwable?) = Unit
        }

        val loadLock = field("loadLock").get(Libsingboxgojni)
        val callers = List(2) { Thread({ Libsingboxgojni.loadOnce() }, "singbox-load-$it") }

        synchronized(loadLock) {
            callers.forEach(Thread::start)
            awaitBlockedCallers(callers)
        }
        callers.forEach { it.join(5_000) }

        assertFalse(callers.any(Thread::isAlive), "loadOnce callers should finish")
        assertEquals(1, logCalls.get(), "only the caller that wins the load lock should attempt loading")
        assertTrue(field("loadAttempted").getBoolean(Libsingboxgojni))
        assertTrue(Libsingboxgojni.libraryLoaded xor (Libsingboxgojni.loadError != null))
    }

    @Test
    fun `late caller observes a terminal result rather than an attempt in progress`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        PersistentLoggers.instance = object : PersistentLogger {
            override fun trace(tag: String, msg: String) = Unit
            override fun debug(tag: String, msg: String) = Unit
            override fun info(tag: String, msg: String) {
                if (msg.startsWith("loadLibrary begin")) {
                    started.countDown()
                    check(release.await(5L, TimeUnit.SECONDS))
                }
            }
            override fun warn(tag: String, msg: String, t: Throwable?) = Unit
            override fun error(tag: String, msg: String, t: Throwable?) = Unit
        }
        val terminalAtReturn = java.util.concurrent.atomic.AtomicBoolean()
        val threadFailure = AtomicReference<Throwable?>()
        val first = Thread({
            try {
                Libsingboxgojni.loadOnce()
            } catch (t: Throwable) {
                threadFailure.compareAndSet(null, t)
            }
        }, "first-libbox-loader").apply { isDaemon = true }
        val late = Thread(
            {
                try {
                    Libsingboxgojni.loadOnce()
                    terminalAtReturn.set(Libsingboxgojni.libraryLoaded xor (Libsingboxgojni.loadError != null))
                } catch (t: Throwable) {
                    threadFailure.compareAndSet(null, t)
                }
            },
            "late-libbox-loader",
        ).apply { isDaemon = true }

        first.start()
        try {
            assertTrue(started.await(5L, TimeUnit.SECONDS))
            late.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L)
            while (late.isAlive && late.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                Thread.yield()
            }
            assertEquals(Thread.State.BLOCKED, late.state)
        } finally {
            release.countDown()
            first.join(5_000L)
            late.join(5_000L)
        }

        assertFalse(first.isAlive || late.isAlive)
        assertEquals(null, threadFailure.get(), "loader threads should not fail")
        assertTrue(terminalAtReturn.get())
    }

    private fun awaitBlockedCallers(callers: List<Thread>) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            if (callers.all { it.state == Thread.State.BLOCKED }) return
            Thread.yield()
        }
        error("loadOnce callers did not both reach the synchronized load guard")
    }

    private fun field(name: String): Field =
        Libsingboxgojni::class.java.getDeclaredField(name).apply { isAccessible = true }
}

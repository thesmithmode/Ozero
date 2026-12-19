package ru.ozero.desktop.engines.byedpi

import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class JvmManagedByeDpiProcessTest {
    @Test
    fun `timeout forces shutdown and checks the child again within the configured budget`() {
        for (exits in listOf(false, true)) {
            val child = Child(exits, interrupt = false)
            assertEquals(exits, JvmManagedByeDpiProcess(child).terminate(37))
            assertEquals(listOf("destroy", "wait 37", "force", "wait 37"), child.events)
        }
    }

    @Test
    fun `interruption forces shutdown once and leaves cleanup retryable while child is alive`() {
        for (exits in listOf(false, true)) {
            val child = Child(exits, interrupt = true)
            try {
                assertEquals(exits, JvmManagedByeDpiProcess(child).terminate(37))
                assertTrue(Thread.currentThread().isInterrupted)
                assertEquals(listOf("destroy", "wait 37", "force"), child.events)
            } finally {
                Thread.interrupted()
            }
        }
    }

    private class Child(private val exits: Boolean, private val interrupt: Boolean) : Process() {
        val events = mutableListOf<String>()
        private val exit = CompletableFuture<Process>()
        override fun pid() = 42L
        override fun onExit() = exit
        override fun isAlive() = !exit.isDone
        override fun exitValue() = 1
        override fun destroy() {
            events += "destroy"
        }

        override fun destroyForcibly(): Process {
            events += "force"
            if (exits) exit.complete(this)
            return this
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            events += "wait ${unit.toMillis(timeout)}"
            if (interrupt) throw InterruptedException()
            return !isAlive
        }

        override fun waitFor(): Int = error("Unbounded wait")
        override fun getOutputStream(): OutputStream = error("Unexpected stdin")
        override fun getInputStream(): InputStream = error("Unexpected stdout")
        override fun getErrorStream(): InputStream = error("Unexpected stderr")
    }
}

package ru.ozero.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopAppProfileBackupActionsTest {
    @Test
    fun `password is wiped after successful failed and cancelled operations`() {
        val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + CoroutineExceptionHandler { _, failure -> failures.add(failure) })
        try {
            runBlocking {
                val success = "success".toCharArray()
                val failure = "failure".toCharArray()
                val cancelled = "cancelled".toCharArray()
                val entered = CompletableDeferred<Unit>()

                withTimeout(10_000) {
                    scope.launchWithPassword(success) { assertEquals("success", String(success)) }.join()
                    scope.launchWithPassword(failure) { throw IllegalStateException("write failed") }.join()
                }
                val running = scope.launchWithPassword(cancelled) {
                    entered.complete(Unit)
                    awaitCancellation()
                }
                try {
                    withTimeout(10_000) { entered.await() }
                } finally {
                    withTimeout(10_000) { running.cancelAndJoin() }
                }

                listOf(success, failure, cancelled).forEach { password ->
                    assertTrue(password.all { it == '\u0000' })
                }
                assertEquals("write failed", failures.single().message)
            }
        } finally {
            scope.coroutineContext[Job]?.cancel()
        }
    }

    @Test
    fun `password is wiped when scope is already cancelled before IO dispatch`() {
        val password = "secret".toCharArray()
        val scope = CoroutineScope(Job().also { it.cancel() })

        runBlocking {
            withTimeout(10_000) { scope.launchWithPassword(password) { error("cancelled scope ran") }.join() }
        }

        assertTrue(password.all { it == '\u0000' })
    }
}

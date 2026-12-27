package ru.ozero.desktop

import androidx.compose.runtime.MutableState
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging

internal fun reportDesktopDiagnosticFlush(stopped: Boolean, flush: (() -> Boolean)?) {
    if (stopped && flush != null && !runCatching { flush() }.getOrDefault(false)) {
        System.err.println("OZERO_DIAGNOSTIC_FLUSH_INCOMPLETE")
    }
}

internal class DesktopShutdownSequence(
    private val stopPolicy: () -> Boolean,
    private val stopEngines: List<() -> Boolean>,
    private val finishTrafficHistory: (Boolean) -> Unit,
) {
    fun stop(): Boolean {
        val thread = Thread.currentThread()
        var interrupted = Thread.interrupted()

        fun attempt(action: () -> Boolean): Boolean {
            return try {
                action()
            } catch (_: InterruptedException) {
                interrupted = true
                false
            } catch (failure: Throwable) {
                DesktopApplicationExceptionLogging.recordCaught("Shutdown", "Stop desktop component", failure)
                false
            } finally {
                if (Thread.interrupted()) interrupted = true
            }
        }

        try {
            val policyStopped = attempt(stopPolicy)
            val enginesStopped = stopEngines.map(::attempt).all { it }
            val allStopped = policyStopped && enginesStopped
            val historyStopped = try {
                finishTrafficHistory(allStopped)
                true
            } catch (failure: InterruptedException) {
                interrupted = true
                DesktopApplicationExceptionLogging.recordCaught("Shutdown", "Finish traffic history", failure)
                false
            } catch (failure: Throwable) {
                DesktopApplicationExceptionLogging.recordCaught("Shutdown", "Finish traffic history", failure)
                false
            } finally {
                if (Thread.interrupted()) interrupted = true
            }
            return allStopped && historyStopped
        } finally {
            if (Thread.interrupted()) interrupted = true
            if (interrupted) thread.interrupt()
        }
    }
}

internal class DesktopShutdownController(
    private val state: MutableState<DesktopShutdownUiState>,
    private val scope: CoroutineScope,
    private val executor: ExecutorService,
    private val blocked: () -> Boolean,
    private val beginShutdown: () -> Unit,
    private val closeCoordinator: () -> Unit,
    private val stop: () -> Boolean,
    private val exit: () -> Unit,
) {
    fun requestShutdown() {
        if (blocked() || state.value == DesktopShutdownUiState.STOPPING) return
        state.value = DesktopShutdownUiState.STOPPING
        beginShutdown()
        val stopTask = executor.submit<Boolean> { stop() }
        scope.launch {
            val stopped = withContext(Dispatchers.IO) {
                try {
                    stopTask.get(DESKTOP_SHUTDOWN_BUDGET_SECONDS, TimeUnit.SECONDS)
                } catch (_: TimeoutException) {
                    stopTask.cancel(true)
                    false
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                } catch (failure: Exception) {
                    DesktopApplicationExceptionLogging.recordCaught("Desktop", "Wait for shutdown", failure)
                    false
                }
            }
            if (stopped) {
                executor.shutdown()
                closeCoordinator()
                exit()
            } else {
                state.value = DesktopShutdownUiState.FAILED
            }
        }
    }

    fun leaveWithLeaseWarning() {
        // A queued click from the old failure dialog must not abort a retry or run exit twice.
        if (state.value != DesktopShutdownUiState.FAILED) return
        state.value = DesktopShutdownUiState.STOPPING
        executor.shutdownNow()
        closeCoordinator()
        exit()
    }
}

private const val DESKTOP_SHUTDOWN_BUDGET_SECONDS = 60L

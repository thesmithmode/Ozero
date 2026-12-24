package ru.ozero.desktop.settings

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/**
 * Native cleanup failures can be suppressed on the original operation error.
 * Return ordinary failures as a value across the IO dispatcher: coroutine
 * stack-trace recovery may otherwise copy the exception and lose that evidence.
 * Cancellation and interruption still pass through runInterruptible.
 */
internal suspend fun <T> runOwnedNativeInterruptible(operation: () -> T): T =
    runInterruptible(Dispatchers.IO) {
        runCatching(operation).onFailure { failure ->
            if (failure is InterruptedException || failure is CancellationException) throw failure
        }
    }.getOrThrow()

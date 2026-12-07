package ru.ozero.desktop.settings

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.WindowExceptionHandler
import kotlinx.coroutines.CoroutineExceptionHandler

internal object DesktopApplicationExceptionLogging {
    private val caughtFailureStore by lazy { DesktopLogStore() }

    fun recordCaught(component: String, operation: String, failure: Throwable) {
        if (failure is kotlinx.coroutines.CancellationException) return
        runCatching { caughtFailureStore.appendCaughtFailure(component, operation, failure) }
            .onFailure { System.err.println("Desktop diagnostics unavailable: ${it.javaClass.name}") }
    }

    fun installDefaultUncaughtExceptionHandler(store: DesktopLogStore = DesktopLogStore()) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous is DesktopUncaughtExceptionHandler) return
        Thread.setDefaultUncaughtExceptionHandler(uncaughtExceptionHandler(store, previous))
    }

    fun uncaughtExceptionHandler(
        store: DesktopLogStore,
        previous: Thread.UncaughtExceptionHandler? = null,
    ): Thread.UncaughtExceptionHandler = DesktopUncaughtExceptionHandler(store, previous)

    fun coroutineExceptionHandler(store: DesktopLogStore): CoroutineExceptionHandler =
        CoroutineExceptionHandler { _, failure ->
            record(store, "Unhandled coroutine failure", failure)
        }

    @OptIn(ExperimentalComposeUiApi::class)
    fun composeWindowExceptionHandler(
        store: DesktopLogStore,
        delegate: WindowExceptionHandler,
    ): WindowExceptionHandler = WindowExceptionHandler { failure ->
        record(store, "Unhandled Compose window failure", failure)
        delegate.onException(failure)
    }

    fun record(store: DesktopLogStore, message: String, failure: Throwable) {
        if (failure is kotlinx.coroutines.CancellationException) return
        runCatching {
            DesktopConnectionDiagnostics.recordFailure(store, "Application", message, failure)
        }
    }

    private class DesktopUncaughtExceptionHandler(
        private val store: DesktopLogStore,
        private val previous: Thread.UncaughtExceptionHandler?,
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, failure: Throwable) {
            record(store, "Unhandled exception on thread ${thread.name}", failure)
            previous?.takeUnless { it === this }?.uncaughtException(thread, failure)
        }
    }
}

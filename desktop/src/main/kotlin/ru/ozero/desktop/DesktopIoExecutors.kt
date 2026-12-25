package ru.ozero.desktop

import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Dedicated daemon workers for blocking desktop process, filesystem, and network work. */
internal object DesktopIoExecutors {
    private const val IO_THREAD_COUNT = 8
    private val threadIds = AtomicInteger()

    val executor: ExecutorService = Executors.newFixedThreadPool(IO_THREAD_COUNT) { task ->
        Thread(task, "ozero-desktop-io-${threadIds.incrementAndGet()}").apply { isDaemon = true }
    }

    // A command may be waiting on every I/O worker. Each child needs its own drain immediately.
    val processOutput = Executor { task ->
        Thread(task, "ozero-process-output-${threadIds.incrementAndGet()}").apply {
            isDaemon = true
            start()
        }
    }
}

package ru.ozero.desktop.vpn.windows.service

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory

/** Bounded shared workers for short startup, ownership checks, deadlines, and cleanup. */
internal object WindowsDirectFlowWorkers {
    private fun factory(name: String) = ThreadFactory { action ->
        Thread(action, name).apply { isDaemon = true }
    }

    val startup = Executors.newFixedThreadPool(8, factory("ozero-direct-start"))
    val cleanup = Executors.newFixedThreadPool(4, factory("ozero-direct-cleanup"))
    val timers = ScheduledThreadPoolExecutor(8, factory("ozero-direct-timer")).apply {
        removeOnCancelPolicy = true
    }
}

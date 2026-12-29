package ru.ozero.desktop.engines.warp

import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap

internal class WarpSocksRelayThreads(private val isRouteActive: () -> Boolean) {
    private val threads = ConcurrentHashMap.newKeySet<Thread>()

    fun start(name: String, action: () -> Unit): Thread = Thread({
        try {
            action()
        } finally {
            threads.remove(Thread.currentThread())
        }
    }, name).apply {
        isDaemon = true
        threads += this
        start()
    }

    fun awaitAll(waitMillis: Long) {
        threads.forEach { thread ->
            if (!await(thread, waitMillis)) throw IOException("WARP SOCKS relay thread did not stop")
        }
    }

    fun await(thread: Thread?, waitMillis: Long = CLOSE_WAIT_MS): Boolean {
        if (thread == null || thread === Thread.currentThread()) return true
        return try {
            thread.join(waitMillis)
            !thread.isAlive
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    fun copy(source: Socket, destination: Socket, stream: InputStream? = null) {
        val input = stream ?: runCatching { source.getInputStream() }.getOrNull() ?: return
        val output = runCatching { destination.getOutputStream() }.getOrNull() ?: return
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        try {
            while (isRouteActive()) {
                val count = try {
                    input.read(buffer)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                if (count < 0 || !isRouteActive()) break
                output.write(buffer, 0, count)
                output.flush()
            }
        } catch (_: IOException) {
            Unit
        } finally {
            if (!isRouteActive()) {
                runCatching { source.close() }
                runCatching { destination.close() }
            }
        }
    }

    private companion object {
        const val COPY_BUFFER_SIZE = 16 * 1024
        const val CLOSE_WAIT_MS = 5_000L
    }
}

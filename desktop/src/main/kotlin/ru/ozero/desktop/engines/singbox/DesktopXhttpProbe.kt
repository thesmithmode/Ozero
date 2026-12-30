package ru.ozero.desktop.engines.singbox

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import ru.ozero.desktop.vpn.core.DesktopProbeWorker
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.enginesingbox.RoutedProbeCancellation
import ru.ozero.enginesingbox.RoutedProbeResult
import ru.ozero.singboxfmt.VLESSBean

internal class DesktopXhttpProbe(
    private val scan: DesktopSingboxServerProbe.Scan,
    private val createXhttp: (VLESSBean, Boolean) -> DesktopXhttpProbeOwner,
    private val probe: (Int, Int, SocksCredentials, RoutedProbeCancellation) -> DesktopServerProbeResult,
    private val cleanup: (DesktopSingboxServerProbe.Scan) -> Boolean,
) {
    fun measure(bean: VLESSBean, ipv6Enabled: Boolean, timeoutMs: Int): DesktopServerProbeResult {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
        val token = scan.registerProbe()
        val result = CompletableFuture<DesktopServerProbeResult>()
        val probeWorker = AtomicReference<DesktopProbeWorker?>()
        val finished = CountDownLatch(1)
        scan.xhttpFinished = finished
        scan.pendingXhttp.set(true)
        val thread = Thread({
            val worker = DesktopProbeWorker(Thread.currentThread()).also { probeWorker.set(it) }
            var measured: DesktopServerProbeResult? = null
            var failure: Exception? = null
            try {
                fun remainingMillis(): Int {
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0 || token.isCancelled()) throw TimeoutException()
                    return TimeUnit.NANOSECONDS.toMillis(remaining - 1).toInt() + 1
                }
                remainingMillis()
                val owner = createXhttp(bean, ipv6Enabled).also { scan.xhttpOwner = it }
                remainingMillis()
                val session = owner.start()
                val remaining = remainingMillis()
                val outcome = probe(session.port, remaining, checkNotNull(session.socksCredentials), token)
                remainingMillis()
                measured = if (session.isAlive()) {
                    outcome
                } else {
                    DesktopServerProbeResult(reason = RoutedProbeResult.Reason.CONNECT)
                }
            } catch (error: Exception) {
                failure = error
            } finally {
                worker.cleanup {
                    val closeFailure = runCatching { scan.xhttpOwner?.close?.invoke() }.exceptionOrNull()
                    if (closeFailure == null) {
                        scan.xhttpOwner = null
                    } else if (failure == null) {
                        failure = IllegalStateException("XHTTP cleanup failed", closeFailure)
                    }
                }
                worker.detach()
                scan.pendingXhttp.set(false)
                finished.countDown()
                if (scan.runFinished.get()) cleanup(scan)
            }
            failure?.let(result::completeExceptionally) ?: result.complete(checkNotNull(measured))
        }, "ozero-xhttp-probe").apply { isDaemon = true }
        try {
            thread.start()
        } catch (failure: Throwable) {
            scan.pendingXhttp.set(false)
            scan.releaseProbe(token)
            throw failure
        }
        return try {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw TimeoutException()
            result.get(remaining, TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            DesktopServerProbeResult(reason = RoutedProbeResult.Reason.TIMEOUT)
        } catch (_: ExecutionException) {
            DesktopServerProbeResult(
                reason = if (System.nanoTime() >= deadline) {
                    RoutedProbeResult.Reason.TIMEOUT
                } else {
                    RoutedProbeResult.Reason.CONNECT
                },
            )
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            DesktopServerProbeResult(reason = RoutedProbeResult.Reason.CONNECT)
        } finally {
            scan.releaseProbe(token)
            if (scan.pendingXhttp.get()) probeWorker.get()?.requestCancellation()
        }
    }
}

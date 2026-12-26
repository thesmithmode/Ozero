package ru.ozero.desktop.engines.opera

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.vpn.core.DesktopInternetVerifier

/** Pinned opera-proxy v1.30.0 emits exactly one selected native dialer address before opening SOCKS. */
internal class OperaEndpointObservation(private val onInvalid: () -> Unit) {
    private val selected = CompletableFuture<String>()
    private val invalid = AtomicBoolean(false)
    private val reported = AtomicBoolean(false)
    val hasReportedEndpoint: Boolean get() = reported.get()

    fun accept(line: String) {
        val endpoint = MARKER.matchEntire(line)?.groupValues?.get(1) ?: return
        reported.set(true)
        val host = runCatching {
            OperaServerAddress.parse("selected.example,$endpoint").ipv4
                .also { require(DesktopInternetVerifier.isGlobalAddress(it)) }
        }.getOrNull()
        if (host == null || !selected.complete(host)) {
            invalid.set(true)
            selected.completeExceptionally(IllegalStateException("Invalid automatic Opera endpoint selection"))
            runCatching(onInvalid)
        }
    }

    fun finish() {
        selected.completeExceptionally(IllegalStateException("Native Opera did not confirm a selected endpoint"))
    }

    fun await(timeoutNanos: Long): String {
        check(timeoutNanos > 0) { "Opera endpoint selection deadline exceeded" }
        val host = selected.get(timeoutNanos, TimeUnit.NANOSECONDS)
        check(!invalid.get()) { "Ambiguous automatic Opera endpoint selection" }
        return host
    }

    private companion object {
        val MARKER = Regex(
            """MAIN +: \d{4}/\d{2}/\d{2} \d{2}:\d{2}:\d{2} main\.go:\d+: INFO +Selected endpoint address: (.*)""",
        )
    }
}

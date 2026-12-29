package ru.ozero.desktop.vpn.linux

import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

internal class LinuxHelperBrokerLeaseState(val mode: String, val cancelRequested: AtomicBoolean? = null) {
    val exitSignal = CompletableFuture<Int>()
    var stopFuture: CompletableFuture<Unit>? = null
    var stopped = false
    var startPending = true
    var startRequestSent = false
    var classifierQuiesceRequested = false
    val cancelledBeforeRequest = CompletableFuture<Unit>()
    var cancellationFailure: LinuxHelperBrokerException? = null
}

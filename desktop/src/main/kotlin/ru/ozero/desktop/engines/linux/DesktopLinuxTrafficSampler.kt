package ru.ozero.desktop.engines.linux

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

internal data class DesktopLinuxTrafficSample(
    val receivedBytes: Long,
    val sentBytes: Long,
)

internal class DesktopLinuxTrafficSampler(
    private val sysClassNet: Path = Paths.get("/sys/class/net"),
) {
    private data class RawCounters(val receivedBytes: Long, val sentBytes: Long)

    private var activeSessionId: Long? = null
    private var activeInterfaceName: String? = null
    private var previousRawCounters: RawCounters? = null
    private var accumulatedReceivedBytes = 0L
    private var accumulatedSentBytes = 0L

    @Synchronized
    fun sample(sessionId: Long, ownedInterfaceName: String): DesktopLinuxTrafficSample? {
        require(sessionId > 0L) { "Invalid Linux traffic session identifier" }
        if (ownedInterfaceName !in OWNED_LINUX_TUN_INTERFACES) {
            previousRawCounters = null
            return null
        }
        if (activeSessionId != sessionId) {
            activeSessionId = sessionId
            activeInterfaceName = null
            previousRawCounters = null
            accumulatedReceivedBytes = 0L
            accumulatedSentBytes = 0L
        }
        if (activeInterfaceName != ownedInterfaceName) {
            activeInterfaceName = ownedInterfaceName
            previousRawCounters = null
        }
        val statistics = sysClassNet.resolve(ownedInterfaceName).resolve("statistics")
        // Linux tunnel RX is traffic received by the host; TX is traffic sent into the tunnel.
        val received = readCounter(statistics.resolve("rx_bytes")) ?: run {
            previousRawCounters = null
            return null
        }
        val sent = readCounter(statistics.resolve("tx_bytes")) ?: run {
            previousRawCounters = null
            return null
        }
        val rawCounters = RawCounters(receivedBytes = received, sentBytes = sent)
        val previous = previousRawCounters
        if (previous == null) {
            previousRawCounters = rawCounters
        } else if (received >= previous.receivedBytes && sent >= previous.sentBytes) {
            accumulatedReceivedBytes = accumulatedReceivedBytes.addSaturated(received - previous.receivedBytes)
            accumulatedSentBytes = accumulatedSentBytes.addSaturated(sent - previous.sentBytes)
            previousRawCounters = rawCounters
        } else {
            previousRawCounters = rawCounters
        }
        return DesktopLinuxTrafficSample(
            receivedBytes = accumulatedReceivedBytes,
            sentBytes = accumulatedSentBytes,
        )
    }

    @Synchronized
    fun reset() {
        activeSessionId = null
        activeInterfaceName = null
        previousRawCounters = null
        accumulatedReceivedBytes = 0L
        accumulatedSentBytes = 0L
    }

    private fun readCounter(path: Path): Long? = runCatching {
        Files.readString(path).trim()
            .takeIf { it.isNotEmpty() && it.length <= MAX_COUNTER_LENGTH && it.all { char -> char in '0'..'9' } }
            ?.toLongOrNull()
    }.getOrNull()

    private companion object {
        val OWNED_LINUX_TUN_INTERFACES = setOf("ozero", "ozero-sbox")
        const val MAX_COUNTER_LENGTH = 32
    }
}

private fun Long.addSaturated(increment: Long): Long =
    if (Long.MAX_VALUE - this < increment) Long.MAX_VALUE else this + increment

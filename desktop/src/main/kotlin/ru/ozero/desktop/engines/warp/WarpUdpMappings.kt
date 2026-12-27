package ru.ozero.desktop.engines.warp

import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit

/** Bounded reply admission; idle destinations cannot permanently exhaust an association. */
internal class WarpUdpMappings(
    private val capacity: Int,
    private val now: () -> Long = System::nanoTime,
) {
    private class Mapping(val encodedAddress: ByteArray, val activeAt: Long, var delivered: Boolean)
    private val recent = linkedMapOf<InetSocketAddress, Mapping>()

    init {
        require(capacity > 0)
    }

    fun record(target: InetSocketAddress, encodedAddress: ByteArray) {
        val previous = recent.remove(target)
        if (recent.size == capacity) recent.remove(recent.keys.first())
        val time = now()
        val delivered = previous != null && previous.delivered && time - previous.activeAt < IDLE_TIMEOUT_NANOS
        recent[target] = Mapping(encodedAddress, time, delivered)
    }

    fun markDelivered(target: InetSocketAddress): Boolean {
        val mapping = recent[target] ?: return false
        if (mapping.delivered) return false
        mapping.delivered = true
        return true
    }

    fun replyAddress(target: InetSocketAddress): ByteArray? {
        val mapping = recent[target] ?: return null
        if (now() - mapping.activeAt >= IDLE_TIMEOUT_NANOS) {
            recent.remove(target)
            return null
        }
        // Only an already-admitted peer can refresh its idle expiry.
        record(target, mapping.encodedAddress)
        return mapping.encodedAddress
    }

    private companion object {
        val IDLE_TIMEOUT_NANOS = TimeUnit.MINUTES.toNanos(2)
    }
}

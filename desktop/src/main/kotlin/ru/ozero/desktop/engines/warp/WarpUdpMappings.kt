package ru.ozero.desktop.engines.warp

import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit

/** Bounded reply admission; idle destinations cannot permanently exhaust an association. */
internal class WarpUdpMappings(
    private val capacity: Int,
    private val now: () -> Long = System::nanoTime,
) {
    private data class Mapping(val encodedAddress: ByteArray, val activeAt: Long)
    private val recent = linkedMapOf<InetSocketAddress, Mapping>()

    init {
        require(capacity > 0)
    }

    fun record(target: InetSocketAddress, encodedAddress: ByteArray) {
        recent.remove(target)
        if (recent.size == capacity) recent.remove(recent.keys.first())
        recent[target] = Mapping(encodedAddress, now())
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

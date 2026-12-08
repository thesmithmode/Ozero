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
    fun sample(ownedInterfaceName: String): DesktopLinuxTrafficSample? {
        if (ownedInterfaceName !in OWNED_LINUX_TUN_INTERFACES) return null
        val statistics = sysClassNet.resolve(ownedInterfaceName).resolve("statistics")
        // Linux tunnel RX is traffic received by the host; TX is traffic sent into the tunnel.
        val received = readCounter(statistics.resolve("rx_bytes")) ?: return null
        val sent = readCounter(statistics.resolve("tx_bytes")) ?: return null
        return DesktopLinuxTrafficSample(receivedBytes = received, sentBytes = sent)
    }

    private fun readCounter(path: Path): Long? = runCatching {
        Files.readString(path).trim().take(MAX_COUNTER_LENGTH).toLongOrNull()?.takeIf { it >= 0L }
    }.getOrNull()

    private companion object {
        val OWNED_LINUX_TUN_INTERFACES = setOf("ozero", "ozero-sbox")
        const val MAX_COUNTER_LENGTH = 32
    }
}

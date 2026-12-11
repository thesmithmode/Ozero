package ru.ozero.desktop.engines.warp

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

internal data class DesktopWarpTrafficSample(
    val receivedBytes: Long,
    val sentBytes: Long,
)

internal class DesktopWarpTrafficSampler(
    private val sysClassNet: Path = Paths.get("/sys/class/net"),
) {
    fun sample(interfaceName: String): DesktopWarpTrafficSample? {
        if (!INTERFACE_NAME.matches(interfaceName)) return null
        val statistics = sysClassNet.resolve(interfaceName).resolve("statistics")
        // Linux TUN counters are from the network device's perspective: TX is host-to-tunnel,
        // and RX is tunnel-to-host.
        val received = readCounter(statistics.resolve("rx_bytes")) ?: return null
        val sent = readCounter(statistics.resolve("tx_bytes")) ?: return null
        return DesktopWarpTrafficSample(receivedBytes = received, sentBytes = sent)
    }

    private fun readCounter(path: Path): Long? = runCatching {
        Files.readString(path).trim()
            .takeIf { it.isNotEmpty() && it.length <= MAX_COUNTER_LENGTH && it.all { char -> char in '0'..'9' } }
            ?.toLongOrNull()
    }.getOrNull()

    private companion object {
        private val INTERFACE_NAME = Regex("ozero[a-f0-9]{9}")
        private const val MAX_COUNTER_LENGTH = 32
    }
}

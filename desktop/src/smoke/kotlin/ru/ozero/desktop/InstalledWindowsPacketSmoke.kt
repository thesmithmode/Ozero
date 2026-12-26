package ru.ozero.desktop

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient
import ru.ozero.desktop.vpn.windows.service.WindowsDirectClassifierImage
import ru.ozero.desktop.vpn.windows.service.WindowsPacketTunnelKind

/** Real installed broker/Wintun exercise using only a fixed documentation-range UDP peer. */
internal object InstalledWindowsPacketSmoke {
    private const val LOCAL = "10.88.0.2"
    private const val REMOTE = "203.0.113.23"
    private const val REMOTE_PORT = 19_671
    private val payload = "OZERO_WINDOWS_PACKET_PROBE".toByteArray(Charsets.US_ASCII)
    private val prefixes = setOf("$REMOTE/32", "198.51.100.2/32")

    fun run(reportStage: (String) -> Unit) {
        check(WindowsDirectClassifierImage.bundledRuntimeAvailable()) { "Bundled classifier runtime is unavailable" }
        reportStage("package:urnetwork-packet-classifier-resource-verified")
        val routesBefore = DesktopWindowsPackageSmoke.routeSnapshot(prefixes)
        check(routesBefore.isEmpty()) { "Packet smoke routes already exist" }
        repeat(2) {
            val session = WindowsNetworkBrokerClient.shared.startPacketSession(
                WindowsPacketTunnelKind.URNETWORK,
                onStage = { reportStage("package:urnetwork-packet-$it") },
            )
            var routes: AutoCloseable? = null
            try {
                routes = WindowsNetworkBrokerClient.shared.activate(
                    RoutePlan(
                        interfaceName = "OzeroUrnet",
                        addresses = listOf("10.88.0.2/32", "fd88::2/128"),
                        mtu = 1500,
                        fwmark = null,
                        tunnelRoutes = listOf("$REMOTE/32"),
                        bypassRoutes = listOf("198.51.100.2/32"),
                    ),
                )
                val installed = DesktopWindowsPackageSmoke.routeSnapshot(prefixes)
                check(prefixes.all { prefix -> installed.any { it.startsWith("$prefix|") } }) {
                    "Packet smoke routes were not installed"
                }
                exchange(session.device)
                reportStage("package:urnetwork-packet-echo-verified")
            } finally {
                routes?.close()
                session.lease.close()
            }
            check(DesktopWindowsPackageSmoke.routeSnapshot(prefixes) == routesBefore) {
                "Packet smoke routes were not restored"
            }
            reportStage("package:urnetwork-packet-routes-restored")
        }
    }

    private fun exchange(device: PacketTunnelDevice) {
        DatagramSocket(InetSocketAddress(InetAddress.getByName(LOCAL), 0)).use { socket ->
            socket.soTimeout = 5_000
            val destination = InetAddress.getByName(REMOTE)
            socket.send(DatagramPacket(payload, payload.size, destination, REMOTE_PORT))
            val reply = awaitReplyPacket(device, socket.localPort)
            device.writePacket(reply)
            val received = DatagramPacket(ByteArray(payload.size + 1), payload.size + 1)
            socket.receive(received)
            check(received.address == destination && received.port == REMOTE_PORT) { "Unexpected packet smoke peer" }
            check(received.length == payload.size && received.data.copyOf(received.length).contentEquals(payload)) {
                "Packet smoke payload did not return through the tunnel"
            }
        }
    }

    private fun awaitReplyPacket(device: PacketTunnelDevice, localPort: Int): ByteArray {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            val packet = device.readPacket()
            if (packet != null) {
                replyFor(packet, localPort)?.let { return it }
            } else {
                Thread.sleep(2)
            }
        }
        error("Packet smoke did not observe the routed UDP datagram")
    }

    internal fun replyFor(packet: ByteArray, localPort: Int): ByteArray? {
        if (packet.size < 28 || (packet[0].toInt() and 0xff) != 0x45 || packet[9].toInt() != 17) return null
        if (!packet.copyOfRange(12, 16).contentEquals(ipv4(LOCAL))) return null
        if (!packet.copyOfRange(16, 20).contentEquals(ipv4(REMOTE))) return null
        val input = ByteBuffer.wrap(packet)
        if ((input.getShort(2).toInt() and 0xffff) != packet.size) return null
        if ((input.getShort(6).toInt() and 0x3fff) != 0) return null
        if ((input.getShort(20).toInt() and 0xffff) != localPort) return null
        if ((input.getShort(22).toInt() and 0xffff) != REMOTE_PORT) return null
        if ((input.getShort(24).toInt() and 0xffff) != payload.size + 8) return null
        if (packet.size != payload.size + 28 || !packet.copyOfRange(28, packet.size).contentEquals(payload)) return null
        return createReply(localPort)
    }

    private fun createReply(localPort: Int): ByteArray {
        val bytes = ByteArray(payload.size + 28)
        val output = ByteBuffer.wrap(bytes)
        output.put(0x45.toByte()).put(0).putShort(bytes.size.toShort()).putShort(0).putShort(0)
        output.put(64).put(17).putShort(0).put(ipv4(REMOTE)).put(ipv4(LOCAL))
        output.putShort(REMOTE_PORT.toShort()).putShort(localPort.toShort()).putShort((payload.size + 8).toShort())
        output.putShort(0).put(payload)
        output.putShort(10, ipv4Checksum(bytes).toShort())
        return bytes
    }

    private fun ipv4(address: String): ByteArray = address.split('.').map { it.toInt().toByte() }.toByteArray()

    private fun ipv4Checksum(bytes: ByteArray): Int {
        var sum = 0
        for (offset in 0 until 20 step 2) {
            sum += ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)
        }
        while (sum ushr 16 != 0) sum = (sum and 0xffff) + (sum ushr 16)
        return sum.inv() and 0xffff
    }
}

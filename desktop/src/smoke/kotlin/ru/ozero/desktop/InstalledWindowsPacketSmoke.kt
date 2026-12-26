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
import ru.ozero.desktop.vpn.windows.service.windowsPacketTunnelOptions

/** Real installed broker/Wintun exercise using only a fixed documentation-range UDP peer. */
internal object InstalledWindowsPacketSmoke {
    private const val URNETWORK_LOCAL = "10.88.0.2"
    private const val REMOTE = "203.0.113.23"
    private const val REMOTE_PORT = 19_671
    private val payload = "OZERO_WINDOWS_PACKET_PROBE".toByteArray(Charsets.US_ASCII)
    private val prefixes = setOf("$REMOTE/32", "198.51.100.2/32")
    private data class Scenario(
        val kind: WindowsPacketTunnelKind,
        val label: String,
    ) {
        val options = windowsPacketTunnelOptions(kind)
        val local: String get() = options.addresses.first().substringBefore('/')
    }

    private val scenarios = listOf(
        Scenario(WindowsPacketTunnelKind.URNETWORK, "urnetwork"),
        Scenario(WindowsPacketTunnelKind.FPTN, "fptn"),
    )

    fun run(reportStage: (String) -> Unit) {
        check(WindowsDirectClassifierImage.bundledRuntimeAvailable()) { "Bundled classifier runtime is unavailable" }
        reportStage("package:urnetwork-packet-classifier-resource-verified")
        val routesBefore = DesktopWindowsPackageSmoke.routeSnapshot(prefixes)
        check(routesBefore.isEmpty()) { "Packet smoke routes already exist" }
        scenarios.forEach { scenario ->
            repeat(2) { runScenario(scenario, routesBefore, reportStage) }
        }
    }

    private fun runScenario(scenario: Scenario, routesBefore: List<String>, reportStage: (String) -> Unit) {
        val session = WindowsNetworkBrokerClient.shared.startPacketSession(
            scenario.kind,
            onStage = { reportStage("package:${scenario.label}-packet-$it") },
        )
        var routes: AutoCloseable? = null
        val result = runCatching {
            routes = WindowsNetworkBrokerClient.shared.activate(
                RoutePlan(
                    interfaceName = scenario.options.name,
                    addresses = scenario.options.addresses,
                    mtu = scenario.options.mtu,
                    fwmark = null,
                    tunnelRoutes = listOf("$REMOTE/32"),
                    bypassRoutes = listOf("198.51.100.2/32"),
                ),
            )
            val installed = DesktopWindowsPackageSmoke.routeSnapshot(prefixes)
            check(prefixes.all { prefix -> installed.any { it.startsWith("$prefix|") } }) {
                "Packet smoke routes were not installed"
            }
            exchange(session.device, scenario.local)
            reportStage("package:${scenario.label}-packet-echo-verified")
        }
        val cleanup = runCatching { closePacketSmokeLeases(routes, session.lease) }
        val restored = runCatching {
            check(DesktopWindowsPackageSmoke.routeSnapshot(prefixes) == routesBefore) {
                "Packet smoke routes were not restored"
            }
        }
        val failures = listOfNotNull(result.exceptionOrNull(), cleanup.exceptionOrNull(), restored.exceptionOrNull())
        if (failures.isNotEmpty()) {
            val primary = failures.first()
            failures.drop(1).filter { it !== primary }.forEach(primary::addSuppressed)
            throw primary
        }
        reportStage("package:${scenario.label}-packet-routes-restored")
    }

    private fun exchange(device: PacketTunnelDevice, local: String) {
        DatagramSocket(InetSocketAddress(InetAddress.getByName(local), 0)).use { socket ->
            socket.soTimeout = 5_000
            val destination = InetAddress.getByName(REMOTE)
            socket.send(DatagramPacket(payload, payload.size, destination, REMOTE_PORT))
            val reply = awaitReplyPacket(device, socket.localPort, local)
            device.writePacket(reply)
            val received = DatagramPacket(ByteArray(payload.size + 1), payload.size + 1)
            socket.receive(received)
            check(received.address == destination && received.port == REMOTE_PORT) { "Unexpected packet smoke peer" }
            check(received.length == payload.size && received.data.copyOf(received.length).contentEquals(payload)) {
                "Packet smoke payload did not return through the tunnel"
            }
        }
    }

    private fun awaitReplyPacket(device: PacketTunnelDevice, localPort: Int, local: String): ByteArray {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            val packet = device.readPacket()
            if (packet != null) {
                replyFor(packet, localPort, local)?.let { return it }
            } else {
                Thread.sleep(2)
            }
        }
        error("Packet smoke did not observe the routed UDP datagram")
    }

    internal fun replyFor(packet: ByteArray, localPort: Int, local: String = URNETWORK_LOCAL): ByteArray? {
        if (packet.size < 28 || (packet[0].toInt() and 0xff) != 0x45 || packet[9].toInt() != 17) return null
        if (!packet.copyOfRange(12, 16).contentEquals(ipv4(local))) return null
        if (!packet.copyOfRange(16, 20).contentEquals(ipv4(REMOTE))) return null
        val input = ByteBuffer.wrap(packet)
        if ((input.getShort(2).toInt() and 0xffff) != packet.size) return null
        if ((input.getShort(6).toInt() and 0x3fff) != 0) return null
        if ((input.getShort(20).toInt() and 0xffff) != localPort) return null
        if ((input.getShort(22).toInt() and 0xffff) != REMOTE_PORT) return null
        if ((input.getShort(24).toInt() and 0xffff) != payload.size + 8) return null
        if (packet.size != payload.size + 28 || !packet.copyOfRange(28, packet.size).contentEquals(payload)) return null
        return createReply(localPort, local)
    }

    private fun createReply(localPort: Int, local: String): ByteArray {
        val bytes = ByteArray(payload.size + 28)
        val output = ByteBuffer.wrap(bytes)
        output.put(0x45.toByte()).put(0).putShort(bytes.size.toShort()).putShort(0).putShort(0)
        output.put(64).put(17).putShort(0).put(ipv4(REMOTE)).put(ipv4(local))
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

internal fun closePacketSmokeLeases(routes: AutoCloseable?, packet: AutoCloseable) {
    val routeFailure = runCatching { routes?.close() }.exceptionOrNull()
    val packetFailure = runCatching { packet.close() }.exceptionOrNull()
    if (routeFailure != null) {
        if (packetFailure != null && packetFailure !== routeFailure) routeFailure.addSuppressed(packetFailure)
        throw routeFailure
    }
    if (packetFailure != null) throw packetFailure
}

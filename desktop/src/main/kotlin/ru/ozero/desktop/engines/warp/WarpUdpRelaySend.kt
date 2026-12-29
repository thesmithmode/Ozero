package ru.ozero.desktop.engines.warp

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.SocketAddress

internal fun sendWarpUdpTargets(
    relay: DatagramSocket,
    decoded: WarpSocksUdpRequest,
    remoteMappings: WarpUdpMappings,
    resolve: (String, Int) -> List<InetSocketAddress>,
    isRouteActive: () -> Boolean,
) {
    // The advertised IPv4 loopback relay cannot carry IPv6 targets.
    val targets = resolve(decoded.host, decoded.port).filter { it.address is Inet4Address }
    for (target in targets) {
        if (!isRouteActive()) break
        try {
            relay.send(DatagramPacket(decoded.payload, decoded.payload.size, target))
            remoteMappings.record(
                target,
                decoded.encodedAddress + byteArrayOf((target.port shr 8).toByte(), target.port.toByte()),
            )
            break // One datagram, one destination; do not fan out on a successful send.
        } catch (_: IOException) {
            Unit
        }
    }
}

internal fun sendWarpUdpReply(relay: DatagramSocket, frame: ByteArray, destination: SocketAddress): Boolean = try {
    relay.send(DatagramPacket(frame, frame.size, destination))
    true
} catch (_: IOException) {
    false
}

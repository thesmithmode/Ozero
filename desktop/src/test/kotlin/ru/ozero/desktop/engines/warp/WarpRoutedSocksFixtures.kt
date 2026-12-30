package ru.ozero.desktop.engines.warp

import java.net.InetAddress
import java.util.concurrent.TimeUnit

internal fun warpSocksConnectRequest(port: Int): ByteArray = byteArrayOf(
    5, 1, 0, 1, 127, 0, 0, 1, (port shr 8).toByte(), port.toByte(),
)

internal fun warpSocksConnectRequest(address: InetAddress, port: Int): ByteArray = byteArrayOf(
    5, 1, 0, 1,
    *address.address,
    (port shr 8).toByte(), port.toByte(),
)

internal fun Thread.joinWarpSocksTestThread(): Boolean {
    join(TimeUnit.SECONDS.toMillis(2))
    return !isAlive
}

internal val WARP_SOCKS_TEST_LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
internal const val WARP_SOCKS_TEST_TELEGRAM_ENDPOINT = "149.154.175.50"
internal const val WARP_SOCKS_TEST_TELEGRAM_WSS_PORT = 443

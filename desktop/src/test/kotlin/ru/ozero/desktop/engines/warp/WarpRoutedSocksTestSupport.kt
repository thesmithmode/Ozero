package ru.ozero.desktop.engines.warp

import java.io.DataInputStream
import org.junit.jupiter.api.Assertions.assertEquals

internal fun handshake(input: DataInputStream, output: java.io.OutputStream, endpoint: WarpRoutedSocksEndpoint) {
    output.write(byteArrayOf(5, 1, 2))
    output.flush()
    assertEquals(5, input.readUnsignedByte())
    assertEquals(2, input.readUnsignedByte())
    val username = endpoint.username.toByteArray(Charsets.US_ASCII)
    val password = endpoint.password.toByteArray(Charsets.US_ASCII)
    output.write(byteArrayOf(1, username.size.toByte()) + username + byteArrayOf(password.size.toByte()) + password)
    output.flush()
    assertEquals(1, input.readUnsignedByte())
    assertEquals(0, input.readUnsignedByte())
}

internal fun connectDomainRequest(host: String, port: Int): ByteArray {
    val hostname = host.toByteArray(Charsets.US_ASCII)
    require(hostname.size in 1..255)
    return byteArrayOf(5, 1, 0, 3, hostname.size.toByte()) + hostname +
        byteArrayOf((port shr 8).toByte(), port.toByte())
}

package ru.ozero.enginesingbox

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

internal class SingboxLocalSocksReadiness {

    suspend fun awaitReady(port: Int): Boolean {
        repeat(LOCAL_SOCKS_READY_ATTEMPTS) { attempt ->
            if (handshake(port)) return true
            if (attempt != LOCAL_SOCKS_READY_ATTEMPTS - 1) delay(LOCAL_SOCKS_READY_RETRY_MS)
        }
        return false
    }

    suspend fun handshake(port: Int): Boolean {
        if (port <= 0) return false
        return withContext(Dispatchers.IO) {
            runCatching {
                Socket().use { socket ->
                    socket.soTimeout = LOCAL_SOCKS_IO_TIMEOUT_MS
                    socket.connect(
                        InetSocketAddress(LOCAL_SOCKS_HOST, port),
                        LOCAL_SOCKS_CONNECT_TIMEOUT_MS,
                    )
                    socket.getOutputStream().apply {
                        write(byteArrayOf(0x05, 0x01, 0x00))
                        flush()
                    }
                    val input = socket.getInputStream()
                    val version = input.read()
                    val method = input.read()
                    version == SOCKS5_VERSION && method == SOCKS5_NO_AUTH
                }
            }.getOrDefault(false)
        }
    }

    private companion object {
        const val LOCAL_SOCKS_HOST = "127.0.0.1"
        const val LOCAL_SOCKS_CONNECT_TIMEOUT_MS = 400
        const val LOCAL_SOCKS_IO_TIMEOUT_MS = 400
        const val LOCAL_SOCKS_READY_ATTEMPTS = 10
        const val LOCAL_SOCKS_READY_RETRY_MS = 100L
        const val SOCKS5_VERSION = 0x05
        const val SOCKS5_NO_AUTH = 0x00
    }
}

package ru.ozero.desktop.engines.tgwss

import java.net.Proxy
import java.net.Socket
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TelegramWssTransportClientsTest {
    @Test
    fun `primary client receives the underlay factory and WARP fallback uses authenticated SOCKS sockets`() {
        val underlayFactory = TelegramUnderlaySocketFactory { _, _ -> Socket() }
        val clients = createTelegramWssTransportClients(
            warpPort = 18_080,
            warpUsername = "session-user",
            warpPassword = "session-password",
            dns = Dns.SYSTEM,
            protectSocket = { true },
            directSocketFactory = underlayFactory,
        )

        try {
            assertSame(underlayFactory, clients.primary.socketFactory)
            assertEquals(Proxy.NO_PROXY, clients.primary.proxy)

            val fallback = requireNotNull(clients.fallback)
            assertNotSame(underlayFactory, fallback.socketFactory)
            assertTrue(fallback.socketFactory is WarpSocksSocketFactory)
            assertEquals(Proxy.NO_PROXY, fallback.proxy)
        } finally {
            close(clients.primary)
            clients.fallback?.let(::close)
        }
    }

    @Test
    fun `without a WARP SOCKS port no fallback client is created`() {
        val underlayFactory = TelegramUnderlaySocketFactory { _, _ -> Socket() }
        val clients = createTelegramWssTransportClients(
            warpPort = null,
            warpUsername = null,
            warpPassword = null,
            dns = Dns.SYSTEM,
            protectSocket = { true },
            directSocketFactory = underlayFactory,
        )

        try {
            assertSame(underlayFactory, clients.primary.socketFactory)
            assertTrue(clients.fallback == null)
        } finally {
            close(clients.primary)
        }
    }

    private fun close(client: OkHttpClient) {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdownNow()
    }
}

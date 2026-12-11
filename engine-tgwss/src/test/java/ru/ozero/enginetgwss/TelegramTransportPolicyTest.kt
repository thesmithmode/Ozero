package ru.ozero.enginetgwss

import android.content.Context
import android.net.ConnectivityManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.Socket
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.VpnSocketProtector
import ru.ozero.enginescore.VpnSocketProtectorHolder

class TelegramTransportPolicyTest {
    @Test
    fun `only tunnel sockets require VPN protection before connecting`() = runTest {
        val context = mockk<Context>()
        every { context.getSystemService(ConnectivityManager::class.java) } returns null
        val warp = mockk<EnginePlugin>()
        coEvery { warp.start(any(), any()) } returns StartResult.Success(10811)
        coEvery { warp.awaitReady() } returns EnginePlugin.ReadyResult.Ready
        coEvery { warp.stop() } returns Unit
        val engine = TelegramWssEngine(context, warp)
        val protector = VpnSocketProtector { false }
        val sockets = mutableListOf<Socket>()
        VpnSocketProtectorHolder.bind(protector) { socket ->
            sockets.add(socket)
            sockets.size == 2
        }
        try {
            val proxy = EngineConfig.TelegramWss(0, tunnelMode = false)
            assertIs<StartResult.Success>(engine.start(proxy, Upstream.None))
            client(engine).socketFactory.createSocket().use { assertFalse(it.isConnected) }
            assertEquals(0, sockets.size)
            assertIs<StartResult.Success>(engine.start(proxy.copy(tunnelMode = true), Upstream.None))
            val factory = client(engine).socketFactory
            assertFailsWith<IOException> { factory.createSocket() }
            assertEquals(true, sockets.single().isClosed)
            factory.createSocket().use { socket ->
                assertEquals(socket, sockets.last())
                assertFalse(socket.isClosed)
            }
            assertEquals(2, sockets.size)
        } finally {
            VpnSocketProtectorHolder.unbind(protector)
            engine.stop()
        }
    }

    // Inspect the configured transport without dialing a public Telegram endpoint.
    private fun client(engine: TelegramWssEngine): OkHttpClient {
        fun field(owner: Any, name: String): Any =
            checkNotNull(owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner))
        val proxy = field(field(engine, "session"), "proxy")
        return field(proxy, "webSockets") as OkHttpClient
    }

    @Test
    fun `IPv6 destination is rejected outside full tunnel and preserved inside it`() {
        val request = SocksRequest(1, ByteArray(16).apply { this[15] = 1 }, 443, 4)
        val bytes = byteArrayOf(5, 1, 0) + request.encode()
        val reply = ByteArrayOutputStream()
        val denied = TelegramSocks.readRequest(DataInputStream(bytes.inputStream()), reply, false)
        assertNull(denied)
        assertContentEquals(byteArrayOf(5, 0, 5, 8, 0, 1, 0, 0, 0, 0, 0, 0), reply.toByteArray())
        reply.reset()
        val accepted = TelegramSocks.readRequest(DataInputStream(bytes.inputStream()), reply, true)
        assertContentEquals(request.encode(), assertNotNull(accepted).encode())
        assertContentEquals(byteArrayOf(5, 0), reply.toByteArray())
    }

    @Test
    fun `stopped relay does not write failure to a disconnected client`() {
        val output = ByteArrayOutputStream()
        val client = mockk<Socket>()
        every { client.getOutputStream() } returns output
        every { client.isClosed } returns true
        val relay = WarpSocksRelay(10811)
        relay.close()
        relay.relay(client, DataInputStream(byteArrayOf().inputStream()), SocksRequest(1, ByteArray(4), 443, 1))
        assertEquals(0, output.size())
    }
}

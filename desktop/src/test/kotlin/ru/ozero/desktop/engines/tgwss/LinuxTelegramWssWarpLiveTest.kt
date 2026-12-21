package ru.ozero.desktop.engines.tgwss

import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import ru.ozero.desktop.engines.warp.DesktopWarpAutoConfig
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.vpn.linux.LinuxTelegramUnderlayRelay

/**
 * Requires the installed Linux helper, a usable physical uplink and Cloudflare/Telegram access.
 * The two requests use separate clients and forbid the raw TCP fallback.
 */
@EnabledIfEnvironmentVariable(named = "OZERO_LINUX_TGWSS_WARP_INTEGRATION", matches = "1")
class LinuxTelegramWssWarpLiveTest {
    @Test
    fun `physical and live WARP routes carry a Telegram authorization exchange`() {
        check(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val profile = runBlocking { DesktopWarpAutoConfig().register().getOrThrow().profile }
        val warp = DesktopWarpConnection()
        try {
            val result = warp.connectEgressOnly(profile, "TGWSS route verification")
                .get(120, TimeUnit.SECONDS)
            assertEquals(DesktopWarpConnection.StartupAttemptResult.Active, result)
            val config = JSONObject(warp.createTelegramWssEngineConfig("{}"))
            LinuxTelegramUnderlayRelay().start().use { underlay ->
                for (route in Route.entries) {
                    checkRoute(config, underlay, route)
                }
                checkOwnerStopped(warp, config)
            }
        } finally {
            warp.cancelConnect()
            assertTrue(warp.stopAndClose(), "WARP or its route leases did not stop")
        }
    }

    private fun checkRoute(config: JSONObject, underlay: LinuxTelegramUnderlayRelay.Session, route: Route) {
        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                if (hostname !in TelegramDestination(1, false).hosts) throw UnknownHostException(hostname)
                return Dns.SYSTEM.lookup(hostname).filterIsInstance<Inet4Address>().filter {
                    TelegramDestination.resolve(it.hostAddress, WSS_PORT) == TelegramDestination(1, false)
                }.ifEmpty { throw UnknownHostException("No allowlisted DC1 address for $hostname") }
            }
        }
        val clients = createTelegramWssTransportClients(
            config.getInt("warpSocksPort"),
            config.getString("warpSocksUsername"),
            config.getString("warpSocksPassword"),
            dns,
            { false },
            underlay.socketFactory(),
        )
        val client = when (route) {
            Route.PHYSICAL -> clients.primary
            Route.WARP -> requireNotNull(clients.fallback)
        }
        val proxy = TelegramWssProxy(
            webSockets = client,
            warpRelay = clients.warpRelay,
            allowRawWarpFallback = false,
        ) {
            listOfNotNull(clients.primary, clients.fallback).forEach {
                it.dispatcher.cancelAll()
                it.connectionPool.evictAll()
                it.dispatcher.executorService.shutdownNow()
            }
        }
        proxy.use {
            val port = it.start()
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 5_000)
                socket.soTimeout = 30_000
                val input = DataInputStream(socket.getInputStream())
                val output = socket.getOutputStream()
                output.write(byteArrayOf(5, 1, 0))
                output.flush()
                assertArrayEquals(byteArrayOf(5, 0), ByteArray(2).also(input::readFully))
                output.write(
                    byteArrayOf(5, 1, 0, 1, 149.toByte(), 154.toByte(), 175.toByte(), 50, 1, 187.toByte()),
                )
                output.flush()
                assertEquals(0, WarpSocksRelay.readResponse(input, 1)[1].toInt(), route.name)
                exchangeAuthorization(input, output)
            }
        }
    }

    private fun checkOwnerStopped(warp: DesktopWarpConnection, config: JSONObject) {
        val factory = WarpSocksSocketFactory(
            config.getInt("warpSocksPort"),
            config.getString("warpSocksUsername"),
            config.getString("warpSocksPassword"),
        )
        factory.createSocket().use { socket ->
            socket.connect(InetSocketAddress("149.154.175.50", WSS_PORT), 10_000)
            socket.soTimeout = 10_000
            warp.closeEgressSession()
            val result = try {
                socket.getInputStream().read()
            } catch (failure: SocketTimeoutException) {
                throw AssertionError("WARP owner stopped but its connection remained open", failure)
            } catch (_: IOException) {
                -1
            }
            assertEquals(-1, result, "WARP owner stopped but its connection remained open")
        }
    }

    private fun exchangeAuthorization(input: DataInputStream, output: java.io.OutputStream) {
        val random = SecureRandom()
        val header = ByteArray(TelegramInit.SIZE).also(random::nextBytes)
        header[0] = 0x42
        header[4] = 1
        val encrypt = cipher(header.copyOfRange(8, 56), Cipher.ENCRYPT_MODE)
        val stream = encrypt.update(ByteArray(TelegramInit.SIZE))
        for (index in 56..59) header[index] = (stream[index].toInt() xor 0xef).toByte()
        header[60] = (stream[60].toInt() xor 1).toByte()
        header[61] = stream[61]
        val decrypt = cipher(header.copyOfRange(8, 56).reversedArray(), Cipher.DECRYPT_MODE)
        val nonce = ByteArray(16).also(random::nextBytes)
        val message = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(0)
            .putLong((System.currentTimeMillis() / 1000L shl 32) or ((System.nanoTime() and 0x3fffffffL) shl 2))
            .putInt(20)
            .putInt(0xbe7e8ef1.toInt())
            .put(nonce)
            .array()
        output.write(header)
        output.write(encrypt.update(byteArrayOf((message.size / 4).toByte()) + message))
        output.flush()

        fun readPlain(size: Int): ByteArray = decrypt.update(ByteArray(size).also(input::readFully))
        val first = readPlain(1)[0].toInt() and 0xff
        val length = if (first == 0x7f) {
            val bytes = readPlain(3)
            val low = bytes[0].toInt() and 0xff
            val middle = bytes[1].toInt() and 0xff
            val high = bytes[2].toInt() and 0xff
            (low or (middle shl 8) or (high shl 16)) * 4
        } else {
            first * 4
        }
        check(length in 36..MAX_RESPONSE_BYTES) { "Invalid Telegram response length" }
        val response = ByteBuffer.wrap(readPlain(length)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0L, response.long)
        response.long
        val payloadLength = response.int
        check(payloadLength in 20..response.remaining()) { "Invalid Telegram response envelope" }
        assertEquals(0x05162463, response.int)
        assertArrayEquals(nonce, ByteArray(16).also(response::get))
    }

    private fun cipher(keyAndIv: ByteArray, mode: Int): Cipher =
        Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(mode, SecretKeySpec(keyAndIv.copyOfRange(0, 32), "AES"), IvParameterSpec(keyAndIv.copyOfRange(32, 48)))
        }

    private enum class Route { PHYSICAL, WARP }

    private companion object {
        const val WSS_PORT = 443
        const val MAX_RESPONSE_BYTES = 1024 * 1024
    }
}

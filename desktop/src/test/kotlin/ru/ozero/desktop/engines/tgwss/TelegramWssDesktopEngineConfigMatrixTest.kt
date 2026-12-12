package ru.ozero.desktop.engines.tgwss

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Dns
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess
import ru.ozero.desktop.vpn.linux.currentLinuxUid

class TelegramWssDesktopEngineConfigMatrixTest {
    @Test
    fun `rejects malformed or oversized configuration before touching networking`() {
        val guardCalls = AtomicInteger()
        val engine = engine(guardCalls)

        assertThrows(RuntimeException::class.java) { engine.start("not-json") }
        assertEquals(
            "TGWSS config is too large",
            assertThrows(IllegalArgumentException::class.java) {
                engine.start("{" + " ".repeat(MAX_CONFIG_LENGTH) + "}")
            }.message,
        )
        assertEquals(0, guardCalls.get())
    }

    @Test
    fun `accepts config size limit and then applies normal required-field validation`() {
        val engine = engine(AtomicInteger())
        val exactLimitJson = "{\"padding\":\"${"x".repeat(MAX_CONFIG_LENGTH - 14)}\"}"

        assertEquals(MAX_CONFIG_LENGTH, exactLimitJson.length)
        val failure = assertThrows(IllegalArgumentException::class.java) { engine.start(exactLimitJson) }
        assertEquals(true, failure.message.orEmpty().contains("running WARP SOCKS endpoint"))
    }

    @Test
    fun `rejects invalid WARP and listener port boundaries`() {
        val engine = engine(AtomicInteger())
        val cases = listOf(
            config(warpPort = -1) to "running WARP SOCKS endpoint",
            config(warpPort = 0) to "running WARP SOCKS endpoint",
            config(warpPort = 65_536) to "running WARP SOCKS endpoint",
            config(warpPort = 1080, listenPort = -1) to "Invalid TGWSS listen port",
            config(warpPort = 1080, listenPort = 65_536) to "Invalid TGWSS listen port",
            config(warpPort = 1080, listenPort = 1080) to "must differ",
        )

        cases.forEach { (json, message) ->
            val failure = assertThrows(IllegalArgumentException::class.java) { engine.start(json) }
            assertEquals(true, failure.message.orEmpty().contains(message), json)
        }
    }

    @Test
    fun `requires nonempty bounded credentials from the accepted character set`() {
        val engine = engine(AtomicInteger())
        val cases = listOf(
            config(warpPort = 1080, username = "") to "per-session WARP SOCKS credentials",
            config(warpPort = 1080, password = "") to "per-session WARP SOCKS credentials",
            config(warpPort = 1080, username = "bad name") to "per-session WARP SOCKS credentials",
            config(warpPort = 1080, password = "p@ss") to "per-session WARP SOCKS credentials",
            config(warpPort = 1080, username = "u".repeat(256)) to "per-session WARP SOCKS credentials",
            config(warpPort = 1080, password = "p".repeat(256)) to "per-session WARP SOCKS credentials",
        )

        cases.forEach { (json, message) ->
            val failure = assertThrows(IllegalArgumentException::class.java) { engine.start(json) }
            assertEquals(true, failure.message.orEmpty().contains(message), json)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `missing helper port prevents listener publication and releases any acquired relay`() {
        val launches = AtomicInteger()
        val process by lazy {
            launches.incrementAndGet()
            FakeBrokerProcess(startResultOverride = JSONObject().put("ready", "READY"))
        }
        val client = LinuxHelperSessionBrokerClient(launchBroker = { process }, expectedUid = { 1000L })
        val guardCalls = AtomicInteger()
        val engine = TelegramWssDesktopEngine(directSocketGuard = {
            guardCalls.incrementAndGet()
            false
        })
        client.use {
            LinuxHelperSessionBroker.installClientForPackageSmoke(client).use {
                val failure = assertThrows(IOException::class.java) {
                    engine.start(config(warpPort = 1080, listenPort = 0))
                }
                if (currentLinuxUid() == 0L) {
                    assertEquals(IllegalArgumentException::class.java, failure.cause?.javaClass)
                    assertEquals(0, launches.get())
                } else {
                    assertEquals("Linux TGWSS helper returned no listening port", failure.message)
                    assertEquals(2, process.requestCount.get())
                }
                assertEquals(0, guardCalls.get())
            }
        }
    }

    private fun engine(guardCalls: AtomicInteger) = TelegramWssDesktopEngine(
        directSocketGuard = { _: Socket ->
            guardCalls.incrementAndGet()
            true
        },
        dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = emptyList()
        },
    )

    private fun config(
        warpPort: Int,
        username: String = "session_user",
        password: String = "session_password",
        listenPort: Int = 0,
    ): String =
        "{\"warpSocksPort\":$warpPort," +
            "\"warpSocksUsername\":\"$username\",\"warpSocksPassword\":\"$password\"," +
            "\"socksPort\":$listenPort}"

    private companion object {
        const val MAX_CONFIG_LENGTH = 16_384
    }
}

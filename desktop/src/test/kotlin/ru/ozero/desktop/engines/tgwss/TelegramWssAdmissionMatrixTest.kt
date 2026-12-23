package ru.ozero.desktop.engines.tgwss

import java.net.InetAddress
import okhttp3.Dns
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TelegramWssAdmissionMatrixTest {
    @Test
    fun `invalid endpoint credentials and listener ports are rejected before opening the underlay`() {
        val engine = TelegramWssDesktopEngine(
            directSocketGuard = { error("Unexpected socket") },
            dns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = error("Unexpected DNS lookup")
            },
        )
        val cases = listOf(
            InvalidField("warpSocksPort", 0, "running WARP SOCKS endpoint"),
            InvalidField("warpSocksPort", 65_536, "running WARP SOCKS endpoint"),
            InvalidField("warpSocksUsername", "", "per-session WARP SOCKS credentials"),
            InvalidField("warpSocksUsername", "user name", "per-session WARP SOCKS credentials"),
            InvalidField("warpSocksPassword", "p".repeat(256), "per-session WARP SOCKS credentials"),
            InvalidField("warpSocksPassword", "päss", "per-session WARP SOCKS credentials"),
            InvalidField("socksPort", -1, "Invalid TGWSS listen port"),
            InvalidField("socksPort", 65_536, "Invalid TGWSS listen port"),
            InvalidField("socksPort", 1080, "must differ"),
        )

        cases.forEach { case ->
            val config = JSONObject()
                .put("warpSocksPort", 1080)
                .put("warpSocksUsername", "user")
                .put("warpSocksPassword", "pass")
                .put("socksPort", 0)
                .put(case.key, case.value)
            val failure = assertThrows(IllegalArgumentException::class.java) {
                engine.start(config.toString())
            }
            assertTrue(failure.message.orEmpty().contains(case.message), case.key)
            engine.closeOwnedResources()
        }
    }

    @Test
    fun `oversized config is rejected before JSON parsing`() {
        val engine = TelegramWssDesktopEngine(directSocketGuard = { error("Unexpected socket") })
        val failure = assertThrows(IllegalArgumentException::class.java) {
            engine.start("{".repeat(16_385))
        }
        assertEquals("TGWSS config is too large", failure.message)
        engine.closeOwnedResources()
    }

    private data class InvalidField(val key: String, val value: Any, val message: String)
}

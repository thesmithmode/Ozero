package ru.ozero.desktop.engines.tgwss

import java.net.InetAddress
import java.net.Socket
import okhttp3.Dns
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TelegramWssDesktopEngineOfflineContractTest {
    @Test
    fun `adapter requires a WARP SOCKS endpoint before starting a session`() {
        var guardedSockets = 0
        val engine = engine { guardedSockets++ }

        val failure = assertThrows(IllegalArgumentException::class.java) {
            engine.start("{}")
        }

        assertEquals("tgwss", engine.id)
        assertTrue(failure.message.orEmpty().contains("running WARP SOCKS endpoint"))
        assertEquals(0, guardedSockets)
    }

    @Test
    fun `adapter requires per-session SOCKS credentials before starting a session`() {
        var guardedSockets = 0
        val engine = engine { guardedSockets++ }

        val failure = assertThrows(IllegalArgumentException::class.java) {
            engine.start("""{"warpSocksPort":1080}""")
        }

        assertTrue(failure.message.orEmpty().contains("per-session WARP SOCKS credentials"))
        assertEquals(0, guardedSockets)
    }

    private fun engine(onGuard: () -> Unit): TelegramWssDesktopEngine = TelegramWssDesktopEngine(
        directSocketGuard = { _: Socket ->
            onGuard()
            true
        },
        dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = emptyList()
        },
    )
}

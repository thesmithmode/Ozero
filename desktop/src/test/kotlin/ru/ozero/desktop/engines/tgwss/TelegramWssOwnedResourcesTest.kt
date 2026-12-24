package ru.ozero.desktop.engines.tgwss

import java.io.IOException
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.vpn.linux.LinuxTelegramRelayStartupFailure

class TelegramWssOwnedResourcesTest {
    @Test
    fun `failed proxy close keeps underlay alive until retry`() {
        val events = mutableListOf<String>()
        val failure = IOException("proxy busy")
        var attempts = 0
        val owned = TelegramWssOwnedResources().apply {
            proxy = AutoCloseable {
                events += "proxy"
                if (++attempts == 1) throw failure
            }
            dnsTransport = AutoCloseable { events += "dns" }
            underlay = AutoCloseable { events += "underlay" }
        }

        assertSame(failure, assertThrows(IOException::class.java) { owned.close() })
        assertEquals(listOf("proxy"), events)
        owned.close()
        owned.close()
        assertEquals(listOf("proxy", "proxy", "dns", "underlay"), events)
    }

    @Test
    fun `failed underlay close retries only the underlay`() {
        val events = mutableListOf<String>()
        val failure = IOException("underlay busy")
        var attempts = 0
        val owned = TelegramWssOwnedResources().apply {
            proxy = AutoCloseable { events += "proxy" }
            dnsTransport = AutoCloseable { events += "dns" }
            underlay = AutoCloseable {
                events += "underlay"
                if (++attempts == 1) throw failure
            }
        }

        assertSame(failure, assertThrows(IOException::class.java) { owned.close() })
        owned.close()
        owned.close()
        assertEquals(listOf("proxy", "dns", "underlay", "underlay"), events)
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `unpublished Linux relay is retained until cleanup and prevents new engine allocation`() {
        val osName = System.getProperty("os.name")
        var allocations = 0
        var stops = 0
        val engine = TelegramWssDesktopEngine(
            directSocketGuard = { error("No socket may start") },
            dns = null,
            startLinuxUnderlay = {
                allocations++
                throw LinuxTelegramRelayStartupFailure(
                    IOException("No valid READY"),
                    AutoCloseable {
                        if (++stops <= 2) throw IOException("relay cleanup pending")
                    },
                )
            },
        )
        val config = JSONObject().put("warpSocksPort", 1080)
            .put("warpSocksUsername", "user").put("warpSocksPassword", "test").toString()
        try {
            System.setProperty("os.name", "Linux")
            assertThrows(LinuxTelegramRelayStartupFailure::class.java) { engine.start(config) }
            assertEquals(1, stops)
            assertThrows(IOException::class.java) { engine.start(config) }
            assertEquals(2, stops)
            assertEquals(1, allocations)
            engine.closeOwnedResources()
            assertEquals(3, stops)
            engine.closeOwnedResources()
            assertEquals(3, stops)
        } finally {
            engine.closeOwnedResources()
            if (osName == null) System.clearProperty("os.name") else System.setProperty("os.name", osName)
        }
    }
}

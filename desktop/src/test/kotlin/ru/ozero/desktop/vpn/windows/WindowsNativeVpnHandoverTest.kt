package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurationException

class WindowsNativeVpnHandoverTest {
    private val profile = "VPN|VGVzdA==|True|00000000-0000-0000-0000-000000000001"

    @Test
    fun `no native VPN starts without changing network state`() {
        val calls = mutableListOf<String>()
        val result = WindowsNativeVpnHandover.withHandover(false, { script, environment ->
            calls += script
            assertTrue(environment.isEmpty())
            ""
        }) { "started" }
        assertEquals("started", result)
        assertEquals(1, calls.size)
    }

    @Test
    fun `native VPN requires consent before disconnect`() {
        val calls = mutableListOf<String>()
        assertThrows(RouteConfigurationException::class.java) {
            WindowsNativeVpnHandover.withHandover(false, { script, _ ->
                calls += script
                profile
            }) { error("unexpected start") }
        }
        assertEquals(1, calls.size)
    }

    @Test
    fun `ambiguous and malformed snapshots never disconnect`() {
        val snapshots = listOf(
            "$profile\n$profile",
            "unexpected",
            "VPN|bad",
            profile.replace("True", "unknown"),
            profile.replace("00000000-0000-0000-0000-000000000001", "1-1-1-1-1"),
        )
        for (snapshot in snapshots) {
            val calls = mutableListOf<String>()
            assertThrows(IllegalArgumentException::class.java) {
                WindowsNativeVpnHandover.withHandover(true, { script, _ ->
                    calls += script
                    snapshot
                }) { error("unexpected start") }
            }
            assertEquals(1, calls.size)
        }
    }

    @Test
    fun `successful handover does not reconnect the previous VPN`() {
        val calls = mutableListOf<Pair<String, Map<String, String>>>()
        val result = WindowsNativeVpnHandover.withHandover(true, { script, environment ->
            calls += script to environment
            if (calls.size == 1) profile else ""
        }) { "started" }
        assertEquals("started", result)
        assertEquals(2, calls.size)
        assertEquals(WindowsNativeVpnHandover.disconnectScript, calls[1].first)
        assertEquals("Test", calls[1].second["VPN_NAME"])
    }

    @Test
    fun `failed startup reconnects only the captured profile`() {
        val calls = mutableListOf<Pair<String, Map<String, String>>>()
        val failure = IllegalStateException("startup")
        val actual = assertThrows(IllegalStateException::class.java) {
            WindowsNativeVpnHandover.withHandover(true, { script, environment ->
                calls += script to environment
                if (calls.size == 1) profile else ""
            }) { throw failure }
        }
        assertSame(failure, actual)
        assertEquals(3, calls.size)
        assertEquals(calls[1].second, calls[2].second)
        assertTrue(calls[2].first.contains("VPN_GUID"))
        assertTrue(calls[2].first.contains("rasdial.exe"))
    }

    @Test
    fun `failed disconnect attempts restoration and preserves the failure`() {
        val calls = mutableListOf<Pair<String, Map<String, String>>>()
        val failure = IllegalStateException("disconnect")
        val actual = assertThrows(IllegalStateException::class.java) {
            WindowsNativeVpnHandover.withHandover(true, { script, environment ->
                calls += script to environment
                when (calls.size) {
                    1 -> profile
                    2 -> throw failure
                    else -> ""
                }
            }) { error("unexpected start") }
        }
        assertSame(failure, actual)
        assertEquals(3, calls.size)
        assertEquals(calls[1].second, calls[2].second)
    }

    @Test
    fun `startup failure without saved credentials reports manual recovery`() {
        val calls = mutableListOf<String>()
        val failure = IllegalStateException("startup")
        val actual = assertThrows(RouteConfigurationException::class.java) {
            WindowsNativeVpnHandover.withHandover(true, { script, _ ->
                calls += script
                if (calls.size == 1) profile.replace("True", "False") else ""
            }) { throw failure }
        }
        assertSame(failure, actual.cause)
        assertEquals(1, actual.suppressed.size)
        assertEquals(2, calls.size)
    }

    @Test
    fun `disconnect script separates discovery from identity validation`() {
        val script = WindowsNativeVpnHandover.disconnectScript
        assertTrue(script.startsWith(". {\n"))
        assertTrue(script.contains("\n}\nif ("))
        assertTrue(script.indexOf("Native VPN changed") > script.indexOf("\n}\nif ("))
        assertTrue(script.contains("}\nif ("))
        assertTrue(script.contains("OZERO_VPN_GUID"))
        assertTrue(script.indexOf("OZERO_VPN_GUID") < script.indexOf("rasdial.exe"))
        assertTrue(script.indexOf("ConnectionStatus -eq 'Disconnected'") > script.indexOf("rasdial.exe"))
        assertTrue(script.contains("Native VPN disconnect timed out"))
        assertTrue(script.contains("Native VPN profile changed during disconnect"))
    }

    @Test
    fun `successful restoration preserves startup failure`() {
        val startup = IllegalStateException("startup")
        var restored = false
        val rollback = WindowsNativeVpnHandover.Rollback { restored = true }

        assertSame(startup, rollback.onFailure(startup))
        assertEquals(true, restored)
    }

    @Test
    fun `failed restoration reports manual recovery and retains both failures`() {
        val startup = IllegalStateException("startup")
        val recovery = IllegalStateException("recovery")
        val failure = WindowsNativeVpnHandover.Rollback { throw recovery }.onFailure(startup)

        assertSame(startup, failure.cause)
        assertSame(recovery, failure.suppressed.single())
        assertEquals(true, failure.message.orEmpty().contains("manual reconnection"))
    }
}

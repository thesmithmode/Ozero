package ru.ozero.desktop.engines.urnetwork

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.TunnelOptions

class WindowsUrnetworkInterfaceCleanupTest {
    @Test
    fun `service configuration checks owned interface index for every command`() {
        val commands = RecordingCommands()
        val environments = mutableListOf<Map<String, String>>()
        val configurator = WindowsUrnetworkInterfaceConfigurator(123) { script, environment ->
            environments.add(environment)
            commands.run(script, environment)
        }
        configurator.configure(options())
        configurator.cleanup(options())
        assertTrue(commands.history.isNotEmpty())
        assertTrue(commands.history.all { it.contains("Tunnel adapter identity changed") })
        assertTrue(environments.all { it["OZERO_TUN_EXPECTED_INDEX"] == "123" })
        assertThrows(IllegalArgumentException::class.java) { WindowsUrnetworkInterfaceConfigurator(0) }
    }

    @Test
    fun `successful cleanup removes owned addresses restores mtu and is idempotent`() {
        val commands = RecordingCommands()
        val configurator = WindowsUrnetworkInterfaceConfigurator(commands::run)
        configurator.configure(options())

        configurator.cleanup(options())
        val commandsAfterCleanup = commands.history.size
        configurator.cleanup(options())

        assertEquals(commandsAfterCleanup, commands.history.size)
        assertEquals(2, commands.removalAttempts)
        assertEquals(2, commands.mtuRestoreAttempts)
        assertTrue(commands.addresses.isEmpty())
        assertEquals(mapOf("IPv4" to 1500, "IPv6" to 1500), commands.mtu)
    }

    @Test
    fun `address cleanup failure keeps ownership for retry`() {
        val commands = RecordingCommands().apply { failNextAddressRemoval = true }
        val configurator = WindowsUrnetworkInterfaceConfigurator(commands::run)
        configurator.configure(options())

        assertThrows(IllegalStateException::class.java) { configurator.cleanup(options()) }
        assertEquals(1, commands.removalAttempts)
        assertEquals(0, commands.mtuRestoreAttempts)

        configurator.cleanup(options())

        assertEquals(3, commands.removalAttempts)
        assertEquals(2, commands.mtuRestoreAttempts)
        assertTrue(commands.addresses.isEmpty())
        assertEquals(mapOf("IPv4" to 1500, "IPv6" to 1500), commands.mtu)
    }

    @Test
    fun `mtu cleanup failure preserves only remaining mtu ownership for retry`() {
        val commands = RecordingCommands().apply { failNextMtuRestore = true }
        val configurator = WindowsUrnetworkInterfaceConfigurator(commands::run)
        configurator.configure(options())

        assertThrows(IllegalStateException::class.java) { configurator.cleanup(options()) }
        assertTrue(commands.addresses.isEmpty())
        assertEquals(1, commands.mtuRestoreAttempts)

        configurator.cleanup(options())

        assertEquals(2, commands.removalAttempts)
        assertEquals(3, commands.mtuRestoreAttempts)
        assertEquals(mapOf("IPv4" to 1500, "IPv6" to 1500), commands.mtu)
    }

    @Test
    fun `failed MTU application retains both snapshots and owned addresses for cleanup`() {
        val commands = RecordingCommands().apply { failNextMtuApply = true }
        val configurator = WindowsUrnetworkInterfaceConfigurator(commands::run)
        assertThrows(IllegalStateException::class.java) { configurator.configure(options()) }
        configurator.cleanup(options())
        assertTrue(commands.addresses.isEmpty())
        assertEquals(2, commands.mtuRestoreAttempts)
        assertEquals(mapOf("IPv4" to 1500, "IPv6" to 1500), commands.mtu)
        assertTrue(commands.history.filter { "NetIPAddress" in it }.all { "-PolicyStore ActiveStore" in it })
    }

    @Test
    fun `device lease does not release adapter until interface cleanup succeeds`() {
        var failCleanup = true
        var cleanupAttempts = 0
        var adapterCloseAttempts = 0
        val lease = RetryableWindowsDeviceLease(AutoCloseable { adapterCloseAttempts++ }) {
            cleanupAttempts++
            if (failCleanup) throw IllegalStateException("cleanup failed")
        }

        assertThrows(IllegalStateException::class.java) { lease.close() }
        assertEquals(0, adapterCloseAttempts)

        failCleanup = false
        lease.close()
        lease.close()

        assertEquals(2, cleanupAttempts)
        assertEquals(1, adapterCloseAttempts)
    }

    private fun options() = TunnelOptions(
        name = "ozero-sbox",
        mtu = 1420,
        addresses = listOf("10.89.0.1/30", "fd89::1/126"),
    )

    private class RecordingCommands {
        val history = mutableListOf<String>()
        val addresses = linkedSetOf<String>()
        val mtu = linkedMapOf("IPv4" to 1500, "IPv6" to 1500)
        var removalAttempts = 0
        var mtuRestoreAttempts = 0
        var failNextAddressRemoval = false
        var failNextMtuRestore = false
        var failNextMtuApply = false

        fun run(script: String, environment: Map<String, String>): String {
            history += script
            when {
                "New-NetIPAddress" in script -> {
                    addresses += environment.getValue("OZERO_TUN_ADDRESS")
                    return "ADDED"
                }
                "Remove-NetIPAddress" in script -> {
                    removalAttempts++
                    if (failNextAddressRemoval) {
                        failNextAddressRemoval = false
                        throw IllegalStateException("address removal failed")
                    }
                    addresses -= environment.getValue("OZERO_TUN_ADDRESS")
                    return "OK"
                }
                "Set-NetIPInterface" in script -> {
                    val family = if ("IPv6" in script) "IPv6" else "IPv4"
                    val requested = environment.getValue("OZERO_TUN_MTU").toInt()
                    if (requested == 1420 && failNextMtuApply) {
                        failNextMtuApply = false
                        throw IllegalStateException("MTU application failed")
                    }
                    if (requested == 1500) {
                        mtuRestoreAttempts++
                        if (failNextMtuRestore) {
                            failNextMtuRestore = false
                            throw IllegalStateException("MTU restore failed")
                        }
                    }
                    mtu[family] = requested
                    return "OK"
                }
                "OZERO_MTU:" in script -> {
                    val family = if ("IPv6" in script) "IPv6" else "IPv4"
                    return "OZERO_MTU:$family:VALUE:${mtu.getValue(family)}"
                }
                else -> return "OK"
            }
        }
    }

    @Test
    fun `adapter identity requires a complete case sensitive success line before configuration`() {
        var output = ""
        val configurator = WindowsUrnetworkInterfaceConfigurator { script, environment ->
            assertTrue("InterfaceDescription" in script)
            assertEquals("ozero-sbox", environment["OZERO_TUN_ALIAS"])
            assertEquals("expected adapter", environment["OZERO_TUN_DESCRIPTION"])
            output
        }
        for (invalid in listOf("", "ok", "NOT OK", "OK: different interface")) {
            output = invalid
            assertThrows(java.io.IOException::class.java) {
                configurator.requireExpectedWintunAdapter(options(), "expected adapter")
            }
        }
        output = "adapter present\r\n OK \r\n"
        configurator.requireExpectedWintunAdapter(options(), "expected adapter")
    }

    @Test
    fun `malformed second MTU snapshot removes only newly added addresses`() {
        val removed = mutableListOf<String>()
        val configurator = WindowsUrnetworkInterfaceConfigurator { script, env ->
            when {
                "New-NetIPAddress" in script ->
                    if (env.getValue("OZERO_TUN_ADDRESS") == "10.89.0.1") "EXISTING" else "note\nADDED"
                "Get-NetIPInterface" in script -> if ("IPv6" in script) "unavailable" else "OZERO_MTU:IPv4:VALUE:1500"
                "Remove-NetIPAddress" in script -> {
                    removed += env.getValue("OZERO_TUN_ADDRESS")
                    "OK"
                }
                else -> error("MTU must not change before both snapshots are available")
            }
        }
        val error = assertThrows(java.io.IOException::class.java) { configurator.configure(options()) }
        assertEquals("Windows tunnel interface MTU snapshot is invalid (IPv6:MISSING_MARKER)", error.message)
        configurator.cleanup(options())
        configurator.cleanup(options())
        assertEquals(listOf("fd89::1"), removed)
    }

    @Test
    fun `MTU uses the observed NlMtu property and restores unsigned values`() {
        val restores = mutableListOf<Pair<String, String>>()
        val configurator = WindowsUrnetworkInterfaceConfigurator { script, env ->
            when {
                "New-NetIPAddress" in script -> "ADDED"
                "Remove-NetIPAddress" in script -> "OK"
                "Set-NetIPInterface" in script -> {
                    assertTrue("-NlMtuBytes" in script)
                    assertTrue("-PolicyStore ActiveStore" in script)
                    assertTrue("[0].NlMtu" in script)
                    if ("Original tunnel MTU was not restored" in script) {
                        assertTrue("[0].NlMtu" in script)
                        assertTrue("[uint32]" in script)
                        restores += (if ("IPv6" in script) "IPv6" else "IPv4") to
                            env.getValue("OZERO_TUN_MTU")
                    }
                    "OK"
                }
                "Get-NetIPInterface" in script -> {
                    assertTrue("-PolicyStore ActiveStore" in script)
                    if ("IPv6" in script) {
                        "#< CLIXML\r\n OZERO_MTU:IPv6:VALUE:4294967295 \r\n"
                    } else {
                        "warning\r\n OZERO_MTU:IPv4:VALUE:1500 \r\n"
                    }
                }
                else -> error("Unexpected command")
            }
        }
        configurator.configure(options())
        configurator.cleanup(options())
        assertEquals(listOf("IPv4" to "1500", "IPv6" to "4294967295"), restores)
    }

    @Test
    fun `MTU snapshot requires one correctly typed family marker`() {
        val cases = mapOf(
            "" to "MISSING_MARKER",
            "OZERO_MTU:IPv4:COUNT" to "INTERFACE_COUNT",
            "OZERO_MTU:IPv4:MISSING" to "MISSING_PROPERTY",
            "OZERO_MTU:IPv4:VALUE:0" to "VALUE",
            "OZERO_MTU:IPv4:VALUE:575" to "VALUE",
            "OZERO_MTU:IPv4:VALUE:4294967296" to "VALUE",
            "OZERO_MTU:IPv4:VALUE:1500\nOZERO_MTU:IPv4:VALUE:1500" to "MULTIPLE_MARKERS",
        )
        cases.forEach { (output, code) ->
            val error = assertThrows(java.io.IOException::class.java) { parseWindowsTunnelMtuSnapshot(output, "IPv4") }
            assertEquals("Windows tunnel interface MTU snapshot is invalid (IPv4:$code)", error.message)
        }
        assertEquals(1500L, parseWindowsTunnelMtuSnapshot("#< CLIXML\nOZERO_MTU:IPv4:VALUE:1500\n", "IPv4"))
        assertEquals(576L, parseWindowsTunnelMtuSnapshot("OZERO_MTU:IPv4:VALUE:576", "IPv4"))
        assertEquals(1280L, parseWindowsTunnelMtuSnapshot("OZERO_MTU:IPv6:VALUE:1280", "IPv6"))
        assertThrows(java.io.IOException::class.java) {
            parseWindowsTunnelMtuSnapshot("OZERO_MTU:IPv6:VALUE:1279", "IPv6")
        }
    }

    @Test
    fun `failed native query has a fixed safe reason without command output`() {
        val configurator = WindowsUrnetworkInterfaceConfigurator { script, _ ->
            if ("Get-NetIPInterface" in script) throw java.io.IOException("untrusted command output")
            "ADDED"
        }
        val error = assertThrows(java.io.IOException::class.java) { configurator.configure(options()) }
        assertEquals("Windows tunnel interface MTU snapshot is invalid (IPv4:QUERY_FAILED)", error.message)
    }
}

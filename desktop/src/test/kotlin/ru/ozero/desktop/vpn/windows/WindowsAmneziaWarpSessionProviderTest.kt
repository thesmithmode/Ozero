package ru.ozero.desktop.vpn.windows

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.WinCrypt
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.file.Path

class WindowsAmneziaWarpSessionProviderTest {
    private val provider = WindowsAmneziaWarpSessionProvider()

    @Test
    fun `service identity matches pinned AmneziaWG tunnel service naming`() {
        val tunnelName = "ozero123456789"

        assertEquals(
            listOf("AmneziaWGTunnel\$$tunnelName", "WireGuardTunnel\$$tunnelName"),
            WindowsAmneziaWarpServiceIdentity.names(tunnelName),
        )
        assertTrue(WindowsAmneziaWarpServiceIdentity.supports("AmneziaWGTunnel\$$tunnelName"))
        assertTrue(WindowsAmneziaWarpServiceIdentity.supports("WireGuardTunnel\$$tunnelName"))
        assertFalse(WindowsAmneziaWarpServiceIdentity.supports("AmneziaWG\$$tunnelName"))
        assertFalse(WindowsAmneziaWarpServiceIdentity.supports("\$AmneziaWGTunnel\$$tunnelName"))
        assertFalse(WindowsAmneziaWarpServiceIdentity.supports("AmneziaWGTunnel\$extra\$$tunnelName"))
        assertFalse(WindowsAmneziaWarpServiceIdentity.supports("AmneziaWGTunnel\$another-service"))
    }

    @Test
    fun `public JNA DPAPI blob has native DWORD and pointer field layout`() {
        val blob = InspectableDataBlob()
        val payload = Memory(1)
        val pointerOffset = if (Native.POINTER_SIZE == 8) 8 else 4
        blob.cbData = 7
        blob.pbData = payload
        blob.write()

        assertEquals(0, blob.offsetOf("cbData"))
        assertEquals(pointerOffset, blob.offsetOf("pbData"))
        assertEquals(pointerOffset + Native.POINTER_SIZE, blob.size())
        assertEquals(7, blob.pointer.getInt(0))
        assertEquals(
            Pointer.nativeValue(payload),
            Pointer.nativeValue(blob.pointer.getPointer(pointerOffset.toLong())),
        )
    }

    @Test
    fun `SCM process status has the native fixed DWORD layout`() {
        val status = InspectableServiceStatus()

        assertEquals(36, status.size())
        assertEquals(28, status.offsetOf("processId"))
        assertEquals(32, status.offsetOf("serviceFlags"))
    }

    @Test
    fun `SCM service config uses a JVM visible JNA structure and reads the owned binary pointer`() {
        val memory = Memory(64)
        memory.clear()
        val binaryPath = Memory(256).apply { setWideString(0, "C:\\ProgramData\\Ozero\\WarpRuntime\\amneziawg.exe") }
        val config = InspectableServiceConfig(memory)
        val binaryPathOffset = if (Native.POINTER_SIZE == 8) 16 else 12
        val displayNameOffset = if (Native.POINTER_SIZE == 8) 56 else 32
        memory.setInt(0, 0x10)
        memory.setPointer(binaryPathOffset.toLong(), binaryPath)
        config.read()

        assertEquals(0, config.offsetOf("serviceType"))
        assertEquals(binaryPathOffset, config.offsetOf("binaryPath"))
        assertEquals(displayNameOffset, config.offsetOf("displayName"))
        assertEquals(if (Native.POINTER_SIZE == 8) 64 else 36, config.size())
        assertEquals(0x10, config.serviceType)
        assertEquals("C:\\ProgramData\\Ozero\\WarpRuntime\\amneziawg.exe", config.binaryPath?.getWideString(0))
    }

    @Test
    fun `service process identity accepts only a running positive PID or stopped zero PID`() {
        val running = WindowsAmneziaWarpServiceStatus().apply {
            currentState = 4
            processId = 1234
        }
        val stopped = WindowsAmneziaWarpServiceStatus().apply {
            currentState = 1
            processId = 0
        }
        val invalid = WindowsAmneziaWarpServiceStatus().apply {
            currentState = 4
            processId = 0
        }

        assertEquals(1234, WindowsAmneziaWarpServiceProcessIdentity.processId(running))
        assertEquals(null, WindowsAmneziaWarpServiceProcessIdentity.processId(stopped))
        assertTrue(WindowsAmneziaWarpServiceProcessIdentity.requireSameRunningProcess(1234, running))
        assertFalse(WindowsAmneziaWarpServiceProcessIdentity.requireSameRunningProcess(1234, stopped))
        assertThrows(IllegalStateException::class.java) {
            WindowsAmneziaWarpServiceProcessIdentity.requireSameRunningProcess(
                1234,
                running.copyWithProcessId(4321),
            )
        }
        assertThrows(IOException::class.java) {
            WindowsAmneziaWarpServiceProcessIdentity.processId(invalid)
        }
    }

    @Test
    fun `multiple SCM process handles share one five second monotonic wait budget`() {
        var now = 0L
        val observedTimeouts = mutableListOf<Int>()
        val handles = List(2) {
            WindowsAmneziaWarpProcessExitHandle { timeoutMillis ->
                observedTimeouts += timeoutMillis
                now += java.util.concurrent.TimeUnit.SECONDS.toNanos(1)
                true
            }
        }

        assertTrue(
            WindowsAmneziaWarpProcessWait.awaitAll(
                handles,
                timeoutMillis = 5_000,
                nowNanos = { now },
            ),
        )
        assertEquals(listOf(5_000, 4_000), observedTimeouts)
    }

    @Test
    fun `process wait accepts no handles and rejects negative timeouts`() {
        assertTrue(WindowsAmneziaWarpProcessWait.awaitAll(emptyList(), timeoutMillis = 0))
        assertThrows(IllegalArgumentException::class.java) {
            WindowsAmneziaWarpProcessWait.awaitAll(emptyList(), timeoutMillis = -1)
        }
    }

    @Test
    fun `runtime ACL reset and fixed SID protection are separate ordered commands`() {
        assertEquals(
            listOf(
                listOf("/reset"),
                listOf(
                    "/inheritance:r",
                    "/grant:r",
                    "*S-1-5-18:(OI)(CI)F",
                    "*S-1-5-32-544:(OI)(CI)F",
                ),
                listOf("/verify"),
            ),
            provider.runtimeAclCommandArguments(),
        )
    }

    @Test
    fun `packaged source manifest matches the Windows stager schema`() {
        val manifest = javaClass.getResourceAsStream("/warp/windows-source-manifest.json")!!
            .use { it.readBytes() }
        val windowsManifest = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            manifest.toString(Charsets.UTF_8).replace("\n", "\r\n").toByteArray(Charsets.UTF_8)
        val expected = WindowsAmneziaWarpManifest.RuntimeIdentity(
            exeSha256 = "b".repeat(64),
            wintunSha256 = "c".repeat(64),
        )

        assertEquals(expected, WindowsAmneziaWarpManifest.parse(manifest))
        assertEquals(expected, WindowsAmneziaWarpManifest.parse(windowsManifest))
    }

    @Test
    fun `source manifest rejects duplicate and unknown fields`() {
        val manifest = javaClass.getResourceAsStream("/warp/windows-source-manifest.json")!!
            .use { it.readBytes().toString(Charsets.UTF_8) }
        val duplicated = manifest.replace(
            "\"runtime\": \"AmneziaWG\",",
            "\"runtime\": \"AmneziaWG\",\n  \"runtime\": \"AmneziaWG\",",
        ).toByteArray()
        val unknown = manifest.replace(
            "\n}",
            ",\n  \"unexpected_field\": \"value\"\n}",
        ).toByteArray()
        val unknownNumeric = manifest.replace(
            "\n}",
            ",\n  \"unexpected_field\": 1\n}",
        ).toByteArray()
        val nonString = manifest.replace("\"runtime\": \"AmneziaWG\"", "\"runtime\": 1").toByteArray()

        assertThrows(IOException::class.java) { WindowsAmneziaWarpManifest.parse(duplicated) }
        assertThrows(IOException::class.java) { WindowsAmneziaWarpManifest.parse(unknown) }
        assertThrows(IOException::class.java) { WindowsAmneziaWarpManifest.parse(unknownNumeric) }
        assertThrows(IOException::class.java) { WindowsAmneziaWarpManifest.parse(nonString) }
    }

    @Test
    fun `service recovery only removes tunnel service owned by its protected runtime binary`() {
        val ownedBinary = Path.of("/ProgramData/Ozero/WarpRuntime/ozero123456789/amneziawg.exe")

        assertTrue(provider.isOwnedServiceBinary("\"$ownedBinary\" /tunnelservice", ownedBinary))
        assertTrue(provider.isOwnedServiceBinary("$ownedBinary /tunnelservice", ownedBinary))
        assertFalse(
            provider.isOwnedServiceBinary(
                "\"/Temp/attacker/amneziawg.exe\" /tunnelservice",
                ownedBinary,
            ),
        )
        assertFalse(provider.isOwnedServiceBinary("\"$ownedBinary.evil\" /tunnelservice", ownedBinary))
    }

    @Test
    fun `routing is delegated to the guarded Windows route lease`() {
        val config = """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32
            DNS = 1.1.1.1

            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 198.51.100.1:2408
        """.trimIndent()

        val updated = provider.withRoutingTableDisabled(config)

        assertTrue(updated.contains("Table = off"))
        assertTrue(updated.indexOf("Table = off") < updated.indexOf("[Peer]"))
        assertTrue(updated.contains("AllowedIPs = 0.0.0.0/0"))
    }

    @Test
    fun `routing override and malformed section layout are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            provider.withRoutingTableDisabled("[Interface]\nTable = auto\n[Peer]\nAllowedIPs = 0.0.0.0/0")
        }
        assertThrows(IllegalArgumentException::class.java) {
            provider.withRoutingTableDisabled("[Interface]\nAddress = 10.0.0.2/32\n[Interface]\n[Peer]")
        }
        assertThrows(IllegalArgumentException::class.java) {
            provider.withRoutingTableDisabled("[Peer]\nAllowedIPs = 0.0.0.0/0")
        }
        assertThrows(IllegalArgumentException::class.java) {
            provider.withRoutingTableDisabled(
                "[Peer]\n[Interface]\nPrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=",
            )
        }
    }

    private class InspectableDataBlob : WinCrypt.DATA_BLOB() {
        fun offsetOf(fieldName: String): Int = fieldOffset(fieldName)
    }

    private class InspectableServiceStatus : WindowsAmneziaWarpServiceStatus() {
        fun offsetOf(fieldName: String): Int = fieldOffset(fieldName)
    }

    private class InspectableServiceConfig(memory: Memory) : WindowsAmneziaWarpServiceConfig(memory) {
        fun offsetOf(fieldName: String): Int = fieldOffset(fieldName)
    }

    private fun WindowsAmneziaWarpServiceStatus.copyWithProcessId(value: Int) =
        WindowsAmneziaWarpServiceStatus().also {
            it.currentState = currentState
            it.processId = value
        }
}

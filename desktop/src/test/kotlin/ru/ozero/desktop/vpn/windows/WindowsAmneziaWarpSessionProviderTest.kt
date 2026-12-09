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
            provider.withRoutingTableDisabled("[Peer]\nAllowedIPs = 0.0.0.0/0")
        }
    }

    private class InspectableDataBlob : WinCrypt.DATA_BLOB() {
        fun offsetOf(fieldName: String): Int = fieldOffset(fieldName)
    }
}

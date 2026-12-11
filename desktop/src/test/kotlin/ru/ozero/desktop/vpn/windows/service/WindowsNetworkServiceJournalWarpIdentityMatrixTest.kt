package ru.ozero.desktop.vpn.windows.service

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsNetworkServiceJournalWarpIdentityMatrixTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `warp recovery rejects each invalid persisted identity before calling backend`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val file = temp.resolve("warp-lease.bin")
        val id = UUID.fromString("00000000-0000-0000-0000-000000000123")
        val malformed = listOf(
            warpRecord(magic = WARP_MAGIC xor 1, state = 1, ownerSid = OWNER, id = id, tunnel = TUNNEL),
            warpRecord(magic = WARP_MAGIC, state = 0, ownerSid = OWNER, id = id, tunnel = TUNNEL),
            warpRecord(magic = WARP_MAGIC, state = 1, ownerSid = "invalid", id = id, tunnel = TUNNEL),
            warpRecord(magic = WARP_MAGIC, state = 1, ownerSid = OWNER, id = id, tunnel = "not-a-tunnel"),
            warpRecord(magic = WARP_MAGIC, state = 1, ownerSid = OWNER, id = id, tunnel = TUNNEL) + byteArrayOf(0),
        )
        var recoveryCalls = 0
        val backend = object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ): RoutePlan = error("not used")

            override fun install(configIni: String, tunnelName: String): AutoCloseable = error("not used")

            override fun recover(tunnelName: String) {
                recoveryCalls++
            }
        }

        malformed.forEach { bytes ->
            Files.write(file, bytes)

            assertThrows(IllegalArgumentException::class.java) { journal.recoverWarpTunnel(backend) }

            assertTrue(Files.readAllBytes(file).contentEquals(bytes))
        }
        assertTrue(recoveryCalls == 0)
    }

    @Test
    fun `warp journal cannot be cleared with a different lease identity`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val expectedId = UUID.randomUUID()
        val file = temp.resolve("warp-lease.bin")
        journal.persistWarpPending(expectedId, OWNER, TUNNEL)
        val persisted = Files.readAllBytes(file)

        assertThrows(IllegalArgumentException::class.java) { journal.clearWarp(UUID.randomUUID()) }

        assertTrue(Files.readAllBytes(file).contentEquals(persisted))
        journal.clearWarp(expectedId)
        assertFalse(Files.exists(file))
    }

    private fun warpRecord(magic: Int, state: Int, ownerSid: String, id: UUID, tunnel: String): ByteArray =
        ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeInt(magic)
                output.writeByte(state)
                output.writeUTF(ownerSid)
                output.writeLong(id.mostSignificantBits)
                output.writeLong(id.leastSignificantBits)
                output.writeUTF(tunnel)
            }
            bytes.toByteArray()
        }

    private companion object {
        const val WARP_MAGIC = 0x4f5a5731
        const val OWNER = "S-1-5-21-1-2-3-1001"
        const val TUNNEL = "ozero123456789"
    }
}

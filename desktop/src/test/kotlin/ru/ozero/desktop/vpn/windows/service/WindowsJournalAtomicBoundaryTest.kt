package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.UserPrincipal
import java.util.UUID

class WindowsJournalAtomicBoundaryTest {
    @TempDir
    lateinit var root: Path
    private val lease = UUID(1, 2)
    private val sid = "S-1-5-21-1"
    private val plan = RoutePlan(
        interfaceName = "ozero",
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/0"),
        bypassRoutes = listOf("198.51.100.8/32"),
    )

    @Test
    fun `missing and uninitialized leases cannot be marked active`() {
        val journal = WindowsNetworkServiceJournal(root)
        assertThrows(IllegalStateException::class.java) { journal.markActive(lease) }
        journal.persistPending(lease, sid, plan)
        val file = root.resolve("network-lease.bin")
        val invalid = Files.readAllBytes(file).apply { this[4] = 0 }
        Files.write(file, invalid)
        val failure = assertThrows(IllegalArgumentException::class.java) { journal.markActive(lease) }
        assertEquals("Invalid Windows lease journal state", failure.message)
        assertArrayEquals(invalid, Files.readAllBytes(file))
    }

    @Test
    fun `oversized temporary record is removed before publication and a fresh attempt succeeds`() {
        val journal = WindowsNetworkServiceJournal(root)
        val failure = assertThrows(IllegalArgumentException::class.java) {
            journal.persistWarpPending(lease, sid, "ozero123456789") { stage ->
                if (stage == WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_VALIDATED) {
                    val temporary = Files.list(root).use { it.toList().single() }
                    Files.write(temporary, ByteArray(128 * 1024 + 1))
                }
            }
        }
        assertEquals("Windows service journal is too large", failure.message)
        assertEquals(0L, Files.list(root).use { it.count() })
        journal.persistWarpPending(lease, sid, "ozero123456789")
        journal.markWarpActive(lease)
        journal.clearWarp(lease)
        assertEquals(0L, Files.list(root).use { it.count() })
    }

    @Test
    fun `a directory cannot receive ownership as a fresh temporary record`() {
        val directory = Files.createDirectory(root.resolve("temporary"))
        val system = UserPrincipal { LOCAL_SYSTEM_SID }
        val failure = assertThrows(IllegalArgumentException::class.java) {
            assignFreshWindowsJournalFileOwner(
                directory, root, system, system, { error("Unexpected check") }, { _, _ -> error("Unexpected owner") },
            )
        }
        assertTrue(failure.message.orEmpty().contains("not a regular file"))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `linked journal directory rejects both activation and new records`() {
        val directory = Files.createDirectory(root.resolve("recovery"))
        val link = Files.createSymbolicLink(root.resolve("alias"), directory)
        val linked = WindowsNetworkServiceJournal(link)
        assertThrows(IllegalArgumentException::class.java) { linked.persistPending(lease, sid, plan) }
        WindowsNetworkServiceJournal(directory).persistPending(lease, sid, plan)
        val file = directory.resolve("network-lease.bin")
        val before = Files.readAllBytes(file)
        assertThrows(IllegalArgumentException::class.java) { linked.markActive(lease) }
        assertArrayEquals(before, Files.readAllBytes(file))
    }

    @Test
    fun `startup trace appends a complete final line and ignores the next one`() {
        val journal = WindowsNetworkServiceJournal(root)
        val stage = WindowsWarpStartupStage.TUNNEL_INSTALLED
        val trace = root.resolve("warp-startup-stage.txt")
        assertThrows(NoSuchFileException::class.java) { journal.recordWarpStartupStage(stage) }
        journal.beginWarpStartupTrace()
        val line = stage.code + System.lineSeparator()
        val prefix = "x".repeat(4096 - line.length)
        Files.writeString(trace, prefix)
        repeat(2) { journal.recordWarpStartupStage(stage) }
        assertEquals(prefix + line, Files.readString(trace))
    }

    @Test
    fun `diagnostic frames omit directory components and tolerate unknown file names`() {
        val failure = IllegalStateException().apply {
            stackTrace = arrayOf(
                StackTraceElement("Worker", "start", null, 41),
                StackTraceElement("Worker", "stop", "private\\local/Worker.kt", 42),
            )
        }
        WindowsNetworkServiceJournal(root).recordFailure("BROKER", failure)
        val log = Files.readString(root.resolve("service-diagnostics.log"))
        assertTrue("Worker.start(?:41)" in log)
        assertTrue("Worker.stop(Worker.kt:42)" in log)
        assertFalse("private" in log)
        assertFalse("local" in log)
    }
}

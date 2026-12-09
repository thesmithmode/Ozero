package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.UserPrincipal
import java.util.UUID

class WindowsWarpStartupJournalCheckpointTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `pending WARP journal reports only fixed atomic write checkpoints`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val stages = mutableListOf<WindowsWarpStartupStage>()

        journal.persistWarpPending(
            UUID.randomUUID(),
            "S-1-5-21-1-2-3-1001",
            "ozero123456789",
            { stages += it },
        )

        assertEquals(
            listOf(
                WindowsWarpStartupStage.PENDING_JOURNAL_STARTED,
                WindowsWarpStartupStage.PENDING_JOURNAL_TARGET_VALIDATED,
                WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_CREATED,
                WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_WRITTEN,
                WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_VALIDATED,
                WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_SIZED,
                WindowsWarpStartupStage.PENDING_JOURNALED,
            ),
            stages,
        )
    }

    @Test
    fun `checkpoint callback failure does not interrupt journal persistence`() {
        val journal = WindowsNetworkServiceJournal(temp)

        journal.persistWarpPending(
            UUID.randomUUID(),
            "S-1-5-21-1-2-3-1001",
            "ozero123456789",
            { error("diagnostic callback failure") },
        )

        assertTrue(Files.isRegularFile(temp.resolve("warp-lease.bin")))
    }

    @Test
    fun `protected temporary path checkpoints use distinct protocol rejection codes`() {
        val stages = listOf(
            WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_WITHIN_PROGRAMDATA,
            WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_REPARSE_VALIDATED,
            WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_ACL_VIEW_AVAILABLE,
            WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_OWNER_VALIDATED,
            WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_WRITE_ACL_VALIDATED,
            WindowsWarpStartupStage.PENDING_JOURNAL_TEMP_OWNER_ASSIGN_STARTED,
        )
        val codes = stages.map(WindowsWarpStartupStage::responseCode)

        assertEquals(listOf(20, 21, 22, 23, 24, 25), codes)
        assertTrue(codes.all { it in 1..255 })
    }

    @Test
    fun `fresh journal owner assignment accepts only direct regular files and LocalSystem`() {
        val file = Files.createTempFile(temp, ".journal.", ".tmp")
        val systemOwner = UserPrincipal { "NT AUTHORITY\\SYSTEM" }
        var assignedPath: Path? = null
        var assignedOwner: UserPrincipal? = null
        val order = mutableListOf<String>()

        assignFreshWindowsJournalFileOwner(
            file,
            temp,
            systemOwner,
            { path ->
                assertEquals(file, path)
                order += "reparse"
            },
        ) { path, owner ->
            assignedPath = path
            assignedOwner = owner
            order += "owner"
        }

        assertEquals(file, assignedPath)
        assertSame(systemOwner, assignedOwner)
        assertEquals(listOf("reparse", "owner"), order)

        var assigned = false
        assertThrows(IllegalArgumentException::class.java) {
            assignFreshWindowsJournalFileOwner(
                file,
                temp.resolve("nested"),
                systemOwner,
                {},
            ) { _, _ -> assigned = true }
        }
        assertThrows(IllegalArgumentException::class.java) {
            assignFreshWindowsJournalFileOwner(
                file,
                temp,
                UserPrincipal { "NT AUTHORITY\\SYSTEM-backup" },
                {},
            ) { _, _ -> assigned = true }
        }
        assertThrows(IllegalArgumentException::class.java) {
            assignFreshWindowsJournalFileOwner(
                file,
                temp,
                UserPrincipal { "BUILTIN\\Administrators" },
                {},
            ) { _, _ -> assigned = true }
        }
        assertFalse(assigned)
    }
}

package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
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
        )
        val codes = stages.map(WindowsWarpStartupStage::responseCode)

        assertEquals((20..24).toList(), codes)
        assertTrue(codes.all { it in 1..255 })
    }
}

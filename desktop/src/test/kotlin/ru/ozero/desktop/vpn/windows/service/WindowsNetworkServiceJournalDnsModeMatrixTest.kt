package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.WindowsDnsBackend
import ru.ozero.desktop.vpn.routing.WindowsDnsOwner
import ru.ozero.desktop.vpn.routing.WindowsDnsRecord
import ru.ozero.desktop.vpn.routing.WindowsDnsSnapshot

class WindowsNetworkServiceJournalDnsModeMatrixTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `all assignment modes survive persistence and failed recovery before a successful retry`() {
        val owner = WindowsDnsOwner(17, "00000000-0000-0000-0000-000000000001", "ozeroTest")
        for (mask in 0..15) {
            for (stage in listOf("identity", "restore", "confirmation")) {
                val directory = Files.createDirectory(temp.resolve("$mask-$stage"))
                val journal = WindowsNetworkServiceJournal(directory)
                val previous = WindowsDnsSnapshot(
                    listOf("192.0.2.53"), listOf("2001:db8::53"),
                    ipv4Automatic = mask and 1 != 0, ipv6Automatic = mask and 2 != 0,
                )
                val desired = WindowsDnsSnapshot(
                    listOf("198.51.100.53"), listOf("2001:db8::54"),
                    ipv4Automatic = mask and 4 != 0, ipv6Automatic = mask and 8 != 0,
                )
                val expectedRecord = WindowsDnsRecord(owner, previous, desired)
                journal.recordOwned(expectedRecord)
                val file = directory.resolve("dns-recovery.bin")
                val bytes = Files.readAllBytes(file)
                val problem = IOException(stage)
                var failing = true
                var restores = 0
                val backend = object : WindowsDnsBackend {
                    override fun isGone(owner: WindowsDnsOwner): Boolean {
                        assertEquals(expectedRecord.owner, owner)
                        if (failing && stage == "identity") throw problem
                        return false
                    }

                    override fun restore(record: WindowsDnsRecord) {
                        assertEquals(expectedRecord, record)
                        restores++
                        if (failing && stage == "restore") throw problem
                    }

                    override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot {
                        assertEquals(owner.index, interfaceIndex)
                        if (failing && stage == "confirmation") {
                            return WindowsDnsSnapshot(listOf("203.0.113.53"), listOf("2001:db8::55"))
                        }
                        return previous
                    }
                }

                val failure = assertThrows(Exception::class.java) {
                    WindowsNetworkServiceJournal(directory).recover(backend)
                }
                if (stage != "confirmation") assertSame(problem, failure)
                assertTrue(bytes.contentEquals(Files.readAllBytes(file)))
                assertEquals(if (stage == "identity") 0 else 1, restores)
                failing = false
                WindowsNetworkServiceJournal(directory).recover(backend)
                assertEquals(if (stage == "identity") 1 else 2, restores)
                assertFalse(Files.exists(file))
            }
        }
    }
}

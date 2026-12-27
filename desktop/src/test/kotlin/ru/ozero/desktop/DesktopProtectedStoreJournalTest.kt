package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.urnetwork.UrnetworkDataProtector
import ru.ozero.desktop.settings.DesktopPrivateFiles
import ru.ozero.desktop.settings.DesktopProtectedStoreCodec
import ru.ozero.desktop.settings.DesktopSingboxProfileStore
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionStore

internal class DesktopProtectedStoreJournalTest {
    @TempDir lateinit var directory: Path
    private class Interrupted : Error()
    private val protector = object : UrnetworkDataProtector {
        override fun protect(value: ByteArray) = value.reversedArray()
        override fun unprotect(value: ByteArray) = value.reversedArray()
    }

    @Test
    fun `legacy snapshots in interrupted transaction are protected and recover without decoding`() {
        val profileText = """{"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],"outbounds":[{"type":"shadowsocks","server":"host.example","server_port":443,"password":"profile-secret"}]}"""
        val path = directory.resolve("profile.json")
        Files.writeString(path, profileText)
        DesktopPrivateFiles.secureOwnedFile(path)
        val profile = DesktopSingboxProfileStore(path, DesktopProtectedStoreCodec(protector))
        val groups = DesktopSubscriptionStore(directory.resolve("catalog.json"), DesktopProtectedStoreCodec(protector))
        val original = DesktopSubscriptionGroup("sub", "Source", "https://example.org/?token=url-secret")
        groups.save(listOf(original))
        val originalCiphertext = Files.readAllBytes(directory.resolve("catalog.json"))
        val journalPath = directory.resolve("rollback")
        val journal = DesktopBackupRecoveryJournal(journalPath) { key, bytes ->
            when (key) {
                DesktopBackupStoreKey.SINGBOX -> profile.restore(bytes)
                DesktopBackupStoreKey.SUBSCRIPTIONS -> groups.restore(bytes)
                else -> error("unexpected store")
            }
        }
        assertThrows(Interrupted::class.java) {
            DesktopBackupStoreTransaction.runDurable(journal) {
                replace(DesktopBackupStoreKey.SINGBOX, profile::snapshot, profile::restore) { profile.save(null) }
                replace(DesktopBackupStoreKey.SUBSCRIPTIONS, groups::snapshot, groups::restore) {
                    groups.save(emptyList())
                    throw Interrupted()
                }
            }
        }
        val recorded = Files.readAllBytes(journalPath).toString(Charsets.ISO_8859_1)
        assertFalse(recorded.contains("profile-secret"))
        assertFalse(recorded.contains("url-secret"))
        journal.recoverIfPresent()
        assertArrayEquals(originalCiphertext, Files.readAllBytes(directory.resolve("catalog.json")))
        assertEquals(profileText, profile.load()?.sourceJson)
        assertEquals(listOf(original), groups.load())
    }
}

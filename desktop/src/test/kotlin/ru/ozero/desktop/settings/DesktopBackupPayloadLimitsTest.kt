package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopBackupPayloadLimitsTest {
    @TempDir
    lateinit var directory: Path
    private val password = "local test passphrase".toCharArray()
    private val empty = DesktopBackupData(DesktopUserPreferences(), emptyList())

    @Test
    fun `backup summary describes optional sections without their contents`() {
        val populated = empty.copy(
            singboxProfileJson = "private-profile",
            masqueProfileJson = "private-registration",
            fptnToken = "private-token",
            masterDnsConfigToml = "private-config",
        )
        for (section in listOf("SingboxProfile", "MasqueProfile", "FptnToken", "MasterDnsConfig")) {
            assertTrue("has$section=false" in empty.toString())
            assertTrue("has$section=true" in populated.toString())
        }
        assertFalse("private-" in populated.toString())
    }

    @Test
    fun `legacy MasterDNS records restore only the original section and validate resolver values`() {
        val document = versionSixDocument().put("version", 3).apply {
            remove("subscriptionGroups")
            remove("byeDpiSettings")
            remove("fptnToken")
        }
        fun restore() = DesktopBackupArchive.decrypt(legacyArchive(document.toString(), 3, password), password)
        val resolvers = JSONArray().put("dns.example")
        document.getJSONObject("masterDns").put("resolvers", resolvers)
        assertEquals(listOf("dns.example"), restore().masterDnsResolvers)
        resolvers.put("bad/resolver")
        val invalid = assertThrows(IOException::class.java) { restore() }
        assertEquals("Backup MasterDNS config is invalid", invalid.message)
        document.put("fptnToken", "unexpected")
        val mixed = assertThrows(IOException::class.java) { restore() }
        assertEquals("Backup data format is not supported", mixed.message)
    }

    @Test
    fun `oversized archive and unsupported token fail before replacing an existing backup`() {
        val file = Files.writeString(directory.resolve("backup"), "previous")
        val invalid = empty.copy(fptnToken = "unknown:private-data")
        val failure = assertThrows(IOException::class.java) { DesktopBackupArchive.write(file, invalid, password) }
        assertEquals("Backup FPTN token is invalid", failure.message)
        assertThrows(IOException::class.java) { DesktopBackupArchive.decrypt(ByteArray(6_300_129), password) }
        assertEquals("previous", Files.readString(file))
    }

    @Test
    fun `aggregate profile bytes and serialized subscription metadata have separate limits`() {
        val group = DesktopSubscriptionGroup("group", "Group", "https://example.test")
        val profiles = List(3) { index ->
            val json = """
                {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],
                 "outbounds":[{"type":"socks","server":"192.0.2.1","server_port":108$index}]}
            """.trimIndent().padEnd(DesktopSubscriptionStore.MAX_PROFILE_BYTES)
            DesktopSubscriptionProfile(DesktopSubscriptionStore.profileId(group.id, json), "Server", json)
        }
        val destination = Files.writeString(directory.resolve("archive"), "previous")
        for (count in 2..3) {
            val data = empty.copy(subscriptionGroups = listOf(group.copy(profiles = profiles.take(count))))
            val failure = assertThrows(IllegalArgumentException::class.java) {
                DesktopBackupArchive.write(destination, data, password)
            }
            val description = if (count == 2) "Subscription data exceeds" else "Subscription profiles exceed"
            assertEquals("$description the backup size limit", failure.message)
            assertEquals("previous", Files.readString(destination))
        }
    }

    @Test
    fun `selected tab survives export and restore`() {
        val data = empty.copy(preferences = DesktopUserPreferences(lastTabId = "settings"))
        val archive = DesktopBackupArchive.encrypt(data, password)
        assertEquals("settings", DesktopBackupArchive.decrypt(archive, password).preferences.lastTabId)
    }
}

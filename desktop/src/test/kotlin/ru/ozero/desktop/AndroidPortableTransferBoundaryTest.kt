package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.corebackup.AppBackupData
import ru.ozero.corebackup.BackupCipher
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopBackupSubscriptionSections
import ru.ozero.desktop.settings.DesktopSubscriptionClient
import ru.ozero.desktop.settings.DesktopSubscriptionRefreshException
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.MAX_SINGBOX_CHAIN_PROFILES
import ru.ozero.singboxfmt.PortableProfileJson
import ru.ozero.singboxfmt.VLESSBean

internal class AndroidPortableTransferBoundaryTest {
    @TempDir
    lateinit var directory: Path

    private val original = DesktopBackupData(
        DesktopUserPreferences(operaServerAddress = "node.example,192.0.2.10:443"),
        emptyList(),
    )

    @Test
    fun `connected only survives Android import restart and backup without direct manual requests`() {
        var requests = 0
        val direct = OkHttpClient.Builder().addInterceptor {
            requests++
            throw java.net.UnknownHostException()
        }.build()
        val client = DesktopSubscriptionClient(secureClient = direct)
        for (auto in listOf(false, true)) {
            val remote = group("Remote", "https://subscription.example", row(1))
                .put("whenConnected", true).put("autoUpdate", auto)
            val parsed = AndroidSingboxBackup.parse(catalogue(remote))
            val path = directory.resolve("subscriptions-$auto")
            DesktopSubscriptionStore(path).save(parsed.groups)
            val stored = DesktopSubscriptionStore(path).load()
            val backup = DesktopBackupSubscriptionSections.encode(stored)
            val restored = DesktopBackupSubscriptionSections.decode(backup).single()
            assertFalse(restored.autoUpdate)
            assertTrue(restored.updateWhenConnectedOnly)
            assertEquals(auto, parsed.pausedConnectedOnlyRefresh)
            assertThrows(DesktopSubscriptionRefreshException::class.java) { client.refresh(restored) }
            assertEquals(0, requests)
            assertEquals(parsed.groups, DesktopSubscriptionStore(path).load())
            backup.getJSONObject(0).put("updateWhenConnectedOnly", "false")
            assertThrows(java.io.IOException::class.java) { DesktopBackupSubscriptionSections.decode(backup) }
        }
    }

    @Test
    fun `legacy archives without portable sections do not overwrite desktop state`() {
        for (version in 1..AppBackupData.CURRENT_VERSION) {
            val root = JSONObject().put("version", version).put("settings", JSONObject().put("autoStart", true))
            assertThrows(NoPortableAndroidConnectionsException::class.java) { decode(root) }
        }
        val newSettings = JSONObject().put("operaRegion", "AS").put("operaSelection", "random")
            .put("operaServerAddress", JSONObject.NULL)
        val transfer = decode(archive().put("settings", newSettings)).data
        assertEquals(setOf(BackupCategory.CORE), transfer.categories)
        assertEquals("AS", transfer.preferences.operaRegion)
        assertEquals("RANDOM", transfer.preferences.operaSelection)
        assertNull(transfer.preferences.operaServerAddress)
        assertEquals(original.warpProfiles, transfer.warpProfiles)
        assertFalse(transfer.containsSubscriptionSection)
        assertFalse(transfer.containsFptnTokenSection)
    }

    @Test
    fun `nonselected invalid connection data does not affect requested category`() {
        val root = archive()
            .put("settings", JSONObject().put("fptnToken", "unparseable"))
            .put("singbox", "not a portable catalogue")
            .put("masque", JSONObject().put("transport", "h3"))
        val transfer = decode(root, setOf(BackupCategory.MASQUE)).data
        assertEquals(setOf(BackupCategory.MASQUE), transfer.categories)
        assertEquals("H3", transfer.masqueTransport)
        assertNull(transfer.masqueProfileJson)
        assertEquals(original.preferences, transfer.preferences)
        assertThrows(Exception::class.java) { decode(root) }
    }

    @Test
    fun `invalid envelope lengths versions and payload encodings fail before transfer`() {
        val malformedUtf8 = byteArrayOf(0xc3.toByte(), 0x28)
        val invalid = listOf(
            byteArrayOf(),
            ByteArray(5),
            ByteArray(10 * 1024 * 1024 + 1),
            BackupCipher.encrypt(malformedUtf8),
            encrypted(JSONObject().put("version", "1")),
            encrypted(JSONObject().put("version", 0)),
            encrypted(JSONObject().put("version", AppBackupData.CURRENT_VERSION + 1)),
        )
        for (bytes in invalid) {
            assertThrows(Exception::class.java) {
                AndroidConnectionBackup.decode(bytes, original, setOf(BackupCategory.CORE))
            }
        }
    }

    @Test
    fun `regular bounded file rejects oversized and directory inputs`() {
        val large = directory.resolve("oversized.ozb")
        Files.newByteChannel(
            large,
            java.nio.file.StandardOpenOption.CREATE_NEW,
            java.nio.file.StandardOpenOption.WRITE,
        ).use {
            it.position(10L * 1024 * 1024)
            it.write(java.nio.ByteBuffer.wrap(byteArrayOf(0)))
        }
        assertFalse(AndroidConnectionBackup.isAndroidArchive(directory))
        assertThrows(IllegalArgumentException::class.java) { read(directory) }
        assertThrows(IllegalArgumentException::class.java) { read(large) }
    }

    @Test
    fun `detected archive symlink neither recognized nor read`() {
        val actual = Files.write(directory.resolve("actual.ozb"), encrypted(archive()))
        val link = directory.resolve("symlink.ozb")
        val created = runCatching { Files.createSymbolicLink(link, actual.fileName) }.isSuccess
        assumeTrue(created, "Filesystem does not permit symbolic links")
        assertTrue(AndroidConnectionBackup.isAndroidArchive(actual))
        assertFalse(AndroidConnectionBackup.isAndroidArchive(link))
        assertThrows(IllegalArgumentException::class.java) { read(link) }
    }

    @Test
    fun `standalone portable selection and disabled automatic refresh are reconstructed`() {
        val remote = group("Remote", "https://subscription.example", row(1)).put("autoUpdate", false)
            .put("delay", 0)
        val local = group("Local", "", row(2)).put("whenConnected", true).put("delay", Int.MAX_VALUE)
        val root = catalogue(remote, local)
            .put("standalone", row(3).getJSONObject("profile"))
        val parsed = AndroidSingboxBackup.parse(root)
        val preferences = parsed.preferences(original.preferences)
        assertEquals(original.preferences.lastEngineId, preferences.lastEngineId)
        assertEquals(parsed.localProfile?.desktopSelectionId(), preferences.singboxSelectionId)
        assertEquals(parsed.localProfile?.sourceJson, parsed.selectedProfile?.sourceJson)
        assertFalse(preferences.singboxAutoSelect)
        assertFalse(parsed.pausedConnectedOnlyRefresh)
        assertEquals(DesktopSubscriptionStore.MIN_UPDATE_MINUTES, parsed.groups[0].autoUpdateDelayMinutes)
        assertEquals(DesktopSubscriptionStore.MAX_UPDATE_MINUTES, parsed.groups[1].autoUpdateDelayMinutes)
        assertFalse(parsed.groups[0].autoUpdate)
        assertFalse(parsed.groups[1].autoUpdate)
        assertFalse(parsed.groups[1].allowInsecureTls)
    }

    @Test
    fun `selected absent and active subscription remain distinct from Auto mode`() {
        val group = group("Remote", "https://subscription.example", row(1))
        val parsed = AndroidSingboxBackup.parse(catalogue(group))
        assertNull(parsed.selectedProfile)
        assertNull(parsed.localProfile)
        assertNull(parsed.preferences(original.preferences).singboxSelectionId)
        assertFalse(parsed.preferences(original.preferences).singboxAutoSelect)
        assertTrue(parsed.groups.single().autoUpdate)
        assertFalse(parsed.groups.single().allowInsecureTls)
        assertFalse(parsed.pausedConnectedOnlyRefresh)
    }

    @Test
    fun `numeric Long profile references preserve selected and chain ordering across catalogues`() {
        val id = Int.MAX_VALUE.toLong() + 1
        val first = group("First", "", row(id))
        val second = group("Second", "", row(id + 1))
        val parsed = AndroidSingboxBackup.parse(
            catalogue(first, second).put("selected", id + 1).put("chain", JSONArray(listOf(id))),
        )
        val firstProfile = parsed.groups[0].profiles.single()
        val secondProfile = parsed.groups[1].profiles.single()
        val preferences = parsed.preferences(original.preferences)
        assertEquals(listOf(firstProfile.id), preferences.singboxChainProfileIds)
        assertEquals(SINGBOX_PROFILE_ID_PREFIX + secondProfile.id, preferences.singboxSelectionId)
        assertEquals(secondProfile.profileJson, parsed.selectedProfile?.sourceJson)
        assertEquals(listOf(0, 1), parsed.groups.map { it.userOrder })
    }

    @Test
    fun `ambiguous references and conflicting standalone selections reject rather than delete selection`() {
        for (bad in listOf("1", 1.5, 0, -2, JSONObject.NULL)) {
            assertThrows(Exception::class.java) {
                AndroidSingboxBackup.parse(catalogue(group("Local", "", row(1))).put("selected", bad))
            }
        }
        for (chain in listOf(listOf(0), listOf(-1), listOf(1, 1), List(MAX_SINGBOX_CHAIN_PROFILES + 1) { it + 1 })) {
            assertThrows(IllegalArgumentException::class.java) {
                AndroidSingboxBackup.parse(
                    catalogue(group("Local", "", row(1))).put("chain", JSONArray(chain)),
                )
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            AndroidSingboxBackup.parse(
                catalogue(group("Local", "", row(1)))
                    .put("selected", -1).put("standalone", row(2).getJSONObject("profile"))
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            AndroidSingboxBackup.parse(catalogue(group("One", "", row(1)), group("Two", "", row(1))))
        }
    }

    @Test
    fun `deduplicated identical canonical profiles cannot create duplicate chain hops`() {
        val first = row(1)
        val duplicate = JSONObject(first.toString()).put("id", 2).put("name", "Alias")
        val root = catalogue(group("Local", "", first, duplicate))
        val selected = AndroidSingboxBackup.parse(root.put("selected", 2))
        assertEquals(1, selected.groups.single().profiles.size)
        assertEquals(1, selected.omittedProfiles)
        assertEquals(
            SINGBOX_PROFILE_ID_PREFIX + selected.groups.single().profiles.single().id,
            selected.preferences(original.preferences).singboxSelectionId
        )
        assertThrows(IllegalArgumentException::class.java) {
            AndroidSingboxBackup.parse(root.put("chain", JSONArray(listOf(1, 2))))
        }
    }

    @Test
    fun `unsafe or unsupported group data is rejected before portable state is returned`() {
        val tooMany = JSONArray(List(DesktopSubscriptionStore.MAX_GROUPS + 1) { JSONObject() })
        assertThrows(IllegalArgumentException::class.java) {
            AndroidSingboxBackup.parse(JSONObject().put("groups", tooMany).put("chain", JSONArray()))
        }
        val oversized = group("Local", "").put("profiles", JSONArray(List(2001) { JSONObject() }))
        assertThrows(IllegalArgumentException::class.java) { AndroidSingboxBackup.parse(catalogue(oversized)) }
        for (name in listOf("", "bad\nname", "a".repeat(DesktopSubscriptionStore.MAX_PROFILE_NAME_LENGTH + 1))) {
            val source = group("Local", "", row(1).put("name", name))
            assertThrows(IllegalArgumentException::class.java) { AndroidSingboxBackup.parse(catalogue(source)) }
        }
        val invalidUrl = group("Remote", "file:///etc/passwd", row(1))
        assertThrows(IllegalArgumentException::class.java) { AndroidSingboxBackup.parse(catalogue(invalidUrl)) }
        val unsupported = row(1).put("profile", JSONObject().put("kind", "arbitrary-native-command"))
        assertThrows(Exception::class.java) {
            AndroidSingboxBackup.parse(catalogue(group("Local", "", unsupported)))
        }
    }

    private fun read(path: Path) = AndroidConnectionBackup.read(path, original, setOf(BackupCategory.CORE))

    private fun decode(root: JSONObject, requested: Set<BackupCategory> = setOf(BackupCategory.CORE)) =
        AndroidConnectionBackup.decode(encrypted(root), original, requested)

    private fun encrypted(root: JSONObject): ByteArray = BackupCipher.encrypt(root.toString().toByteArray())

    private fun archive() = JSONObject().put("version", AppBackupData.CURRENT_VERSION)

    private fun catalogue(vararg groups: JSONObject) = JSONObject().put("groups", JSONArray(groups.toList()))
        .put("chain", JSONArray())

    private fun group(name: String, url: String, vararg rows: JSONObject) = JSONObject()
        .put("name", name).put("url", url).put("builtIn", true).put("autoUpdate", true)
        .put("delay", 60).put("whenConnected", false).put("profiles", JSONArray(rows.toList()))

    private fun row(id: Long) = JSONObject().put("id", id).put("name", "Profile $id")
        .put(
            "profile",
            PortableProfileJson.encode(
                VLESSBean().apply {
                    serverAddress = "node.example"
                    serverPort = 443
                    uuid = UUID(0, id).toString()
                    encryption = "none"
                    security = "tls"
                    allowInsecure = true
                }
            )
        )
}

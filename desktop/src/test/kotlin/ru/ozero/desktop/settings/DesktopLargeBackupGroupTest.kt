package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.corebackup.contract.androidXhttpBean
import ru.ozero.desktop.AndroidSingboxBackup
import ru.ozero.singboxfmt.PortableProfileJson
import ru.ozero.singboxfmt.VLESSBean

class DesktopLargeBackupGroupTest {
    private fun androidGroup(count: Int, url: String): JSONObject {
        val profiles = JSONArray()
        repeat(count) { index ->
            val bean = androidXhttpBean().apply { serverAddress = "node-$index.example" }
            profiles.put(
                JSONObject().put("id", index + 1).put("name", "Node $index")
                    .put("profile", PortableProfileJson.encode(bean)),
            )
        }
        val group = JSONObject().put("name", "Group").put("url", url).put("autoUpdate", false)
            .put("whenConnected", false).put("delay", 60).put("profiles", profiles)
        return JSONObject().put("groups", JSONArray().put(group)).put("chain", JSONArray())
    }

    private fun androidNativeRow(id: Int): JSONObject {
        val bean = VLESSBean().apply {
            serverAddress = "node-$id.example"
            serverPort = 443
            uuid = UUID(0, id.toLong()).toString()
            encryption = "none"
            security = "tls"
            allowInsecure = true
        }
        return JSONObject().put("id", id).put("name", "Profile $id")
            .put("profile", PortableProfileJson.encode(bean))
    }

    @Test
    fun `local Android catalogue survives desktop backup without losing profiles`() {
        val restored = AndroidSingboxBackup.parse(androidGroup(51, ""))
        assertEquals(51, restored.groups.single().profiles.size)
        assertEquals(0, restored.omittedProfiles)
        assertEquals(
            restored.groups,
            DesktopBackupSubscriptionSections.decode(DesktopBackupSubscriptionSections.encode(restored.groups)),
        )
        val oversized = androidGroup(DesktopSubscriptionStore.MAX_LOCAL_PROFILES_PER_GROUP + 1, "")
        assertThrows(IllegalArgumentException::class.java) { AndroidSingboxBackup.parse(oversized) }
    }

    @Test
    fun `remote limit and backup section byte limit remain enforced`() {
        val remote = AndroidSingboxBackup.parse(androidGroup(51, "https://sub.example/list"))
        assertEquals(DesktopSubscriptionStore.MAX_PROFILES_PER_GROUP, remote.groups.single().profiles.size)
        assertEquals(1, remote.omittedProfiles)
        val local = AndroidSingboxBackup.parse(androidGroup(51, "")).groups
        val encoded = DesktopBackupSubscriptionSections.encode(local)
        encoded.getJSONObject(0).put("url", "https://sub.example/list")
        assertThrows(IOException::class.java) { DesktopBackupSubscriptionSections.decode(encoded) }
        assertThrows(IOException::class.java) {
            DesktopBackupSubscriptionSections.decode(JSONArray().put("x".repeat(4 * 1024 * 1024)))
        }
    }

    @Test
    fun `desktop backup preserves a repeated local profile`() {
        val group = AndroidSingboxBackup.parse(androidGroup(1, "")).groups.single()
        val profile = group.profiles.single()
        val duplicate = profile.copy(
            id = DesktopSubscriptionStore.localDuplicateProfileId(profile.id, 1),
            localOccurrence = 1,
        )
        val groups = listOf(group.copy(profiles = listOf(profile, duplicate)))
        assertEquals(
            groups,
            DesktopBackupSubscriptionSections.decode(DesktopBackupSubscriptionSections.encode(groups)),
        )
    }

    @Test
    fun `encrypted desktop backup restores selected local repetition and chain`(@TempDir directory: Path) {
        val root = androidGroup(0, "")
        val rows = root.getJSONArray("groups").getJSONObject(0).getJSONArray("profiles")
        rows.put(androidNativeRow(1)).put(androidNativeRow(2))
        val group = AndroidSingboxBackup.parse(root).groups.single()
        val first = group.profiles[0]
        val other = group.profiles[1]
        val duplicate = first.copy(
            id = DesktopSubscriptionStore.localDuplicateProfileId(first.id, 1),
            localOccurrence = 1,
        )
        val groups = listOf(group.copy(profiles = listOf(first, duplicate, other)))
        val preferences = DesktopUserPreferences(
            lastEngineId = "singbox",
            selectedServerId = "sb-${duplicate.id}",
            singboxSelectionId = "sb-${duplicate.id}",
            singboxPinnedProfileId = duplicate.id,
            singboxChainProfileIds = listOf(duplicate.id, other.id),
        )
        val source = DesktopSubscriptionStore(directory.resolve("source-subscriptions"))
        source.save(groups)
        val archive = directory.resolve("backup.ozbk")
        val password = "backup-password".toCharArray()
        val data = DesktopBackupData(preferences, emptyList(), subscriptionGroups = source.load())
        DesktopBackupArchive.write(archive, data, password)

        val restored = DesktopBackupArchive.read(archive, password)
        val destination = DesktopSubscriptionStore(directory.resolve("restored-subscriptions"))
        destination.save(restored.subscriptionGroups)
        val preferenceStore = DesktopPreferencesStore(directory.resolve("restored-preferences"))
        preferenceStore.save(restored.preferences)
        val reopened = destination.load().single().profiles
        val selected = reopened.single { it.id == duplicate.id }
        val reopenedPreferences = preferenceStore.load()
        assertEquals(groups, destination.load())
        assertEquals(1, selected.localOccurrence)
        assertEquals(first.profileJson, selected.profileJson)
        assertEquals("sb-${duplicate.id}", reopenedPreferences.selectedServerId)
        assertEquals("sb-${duplicate.id}", reopenedPreferences.singboxSelectionId)
        assertEquals(duplicate.id, reopenedPreferences.singboxPinnedProfileId)
        assertEquals(listOf(duplicate.id, other.id), reopenedPreferences.singboxChainProfileIds)
        assertTrue(reopened.single { it.id == other.id }.profileJson != selected.profileJson)
    }

    @Test
    fun `Android local selection and chain survive reopening`(@TempDir directory: Path) {
        val root = androidGroup(3, "")
        root.put("selected", 3).put("pinnedProfile", 3).put("chain", JSONArray().put(3).put(2))
        val restored = AndroidSingboxBackup.parse(root)
        val profiles = restored.groups.single().profiles
        assertEquals(3, profiles.size)
        assertEquals(null, profiles[0].localOccurrence)
        assertEquals(0, restored.omittedProfiles)
        val preferences = restored.preferences(DesktopUserPreferences())
        assertEquals(profiles[2].id, preferences.singboxPinnedProfileId)
        assertEquals("sb-${profiles[2].id}", preferences.singboxSelectionId)
        assertEquals(listOf(profiles[2].id, profiles[1].id), preferences.singboxChainProfileIds)
        val store = DesktopSubscriptionStore(directory.resolve("subscriptions.json"))
        store.save(restored.groups)
        assertEquals(restored.groups, store.load())
        assertEquals(
            restored.groups,
            DesktopBackupSubscriptionSections.decode(DesktopBackupSubscriptionSections.encode(store.load())),
        )
    }

    @Test
    fun `backup section enforces the exact byte boundary`() {
        val limit = 4 * 1024 * 1024
        val atLimit = JSONArray().put("x".repeat(limit - 4))
        val aboveLimit = JSONArray().put("x".repeat(limit - 3))
        assertEquals(limit, atLimit.toString().toByteArray(Charsets.UTF_8).size)
        assertEquals(
            "Backup subscription group is invalid",
            assertThrows(IOException::class.java) { DesktopBackupSubscriptionSections.decode(atLimit) }.message,
        )
        assertEquals(
            "Backup subscription data exceeds the size limit",
            assertThrows(IOException::class.java) { DesktopBackupSubscriptionSections.decode(aboveLimit) }.message,
        )
    }

    @Test
    fun `oversized saved local group leaves existing backup and store intact`(@TempDir directory: Path) {
        val group = DesktopSubscriptionGroup("group", "Group", "", autoUpdate = false)
        val profiles = List(2) { index ->
            val json = """
                {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],
                 "outbounds":[{"type":"socks","server":"192.0.2.1","server_port":108$index}]}
            """.trimIndent().padEnd(DesktopSubscriptionStore.MAX_PROFILE_BYTES)
            DesktopSubscriptionProfile(DesktopSubscriptionStore.profileId(group.id, json), "Server", json)
        }
        val groups = listOf(group.copy(profiles = profiles))
        val storePath = directory.resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(storePath)
        store.save(groups)
        assertEquals(groups, store.load())
        val stored = Files.readAllBytes(storePath)
        assertTrue(stored.size > 4 * 1024 * 1024)
        assertTrue(stored.size.toLong() < DesktopSubscriptionStore.MAX_STORE_BYTES)

        val destination = directory.resolve("backup")
        val password = "backup-password".toCharArray()
        val empty = DesktopBackupData(DesktopUserPreferences(), emptyList())
        DesktopBackupArchive.write(destination, empty, password)
        val previousBackup = Files.readAllBytes(destination)
        val failure = assertThrows(IllegalArgumentException::class.java) {
            DesktopBackupArchive.write(destination, empty.copy(subscriptionGroups = store.load()), password)
        }
        assertEquals("Subscription data exceeds the backup size limit", failure.message)
        assertArrayEquals(previousBackup, Files.readAllBytes(destination))
        assertArrayEquals(stored, Files.readAllBytes(storePath))
        assertEquals(groups, store.load())
        assertEquals(empty, DesktopBackupArchive.read(destination, password))
    }

    @Test
    fun `maximum Android local catalogue survives an encrypted desktop backup`() {
        val root = androidGroup(DesktopSubscriptionStore.MAX_LOCAL_PROFILES_PER_GROUP, "")
        val groups = AndroidSingboxBackup.parse(root).groups
        val source = DesktopBackupData(
            preferences = DesktopUserPreferences(),
            warpProfiles = emptyList(),
            subscriptionGroups = groups,
        )
        val password = "backup-password".toCharArray()
        val restored = DesktopBackupArchive.decrypt(DesktopBackupArchive.encrypt(source, password), password)
        assertEquals(groups, restored.subscriptionGroups)
    }

    @Test
    fun `local catalogue accepts its maximum including selected profile and rejects one more`() {
        val limit = DesktopSubscriptionStore.MAX_LOCAL_PROFILES_PER_GROUP
        val root = androidGroup(0, "").put("selected", limit)
        val profiles = root.getJSONArray("groups").getJSONObject(0).getJSONArray("profiles")
        (1..limit).forEach { profiles.put(androidNativeRow(it)) }
        val restored = AndroidSingboxBackup.parse(root)
        assertEquals(limit, restored.groups.single().profiles.size)
        assertEquals(0, restored.omittedProfiles)
        assertEquals(restored.groups.single().profiles.last().profileJson, restored.selectedProfile!!.sourceJson)
        profiles.put(androidNativeRow(limit + 1))
        assertThrows(IllegalArgumentException::class.java) { AndroidSingboxBackup.parse(root) }
    }

    @Test
    fun `invalid local row beyond fifty rejects the transfer`() {
        val root = androidGroup(50, "").put("selected", 50)
        val profiles = root.getJSONArray("groups").getJSONObject(0).getJSONArray("profiles")
        val invalid = JSONObject().put("kind", "unrecognized-portable-kind")
        profiles.put(androidNativeRow(51).put("profile", invalid))
        assertThrows(IllegalArgumentException::class.java) { AndroidSingboxBackup.parse(root) }
    }
}

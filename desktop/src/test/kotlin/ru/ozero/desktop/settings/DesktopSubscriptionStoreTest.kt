package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopSubscriptionStoreTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `store atomically round trips subscription URL and generated profiles`() {
        val store = DesktopSubscriptionStore(temp.resolve("subscriptions.json"))
        val original = listOf(group())

        store.save(original)

        assertEquals(original, store.load())
    }

    @Test
    fun `store rejects profile JSON without a validated loopback SOCKS endpoint`() {
        val store = DesktopSubscriptionStore(temp.resolve("subscriptions.json"))
        val invalid = group().copy(profiles = listOf(profile(profileJson = "{}")))

        assertThrows(IllegalArgumentException::class.java) { store.save(listOf(invalid)) }
    }

    @Test
    fun `store refuses a symlink as its read path`() {
        val target = temp.resolve("target.json")
        Files.writeString(target, "{}")
        val link = temp.resolve("subscriptions.json")
        val linkCreated = runCatching { Files.createSymbolicLink(link, target.fileName) }.isSuccess
        assumeTrue(linkCreated, "Symbolic links are unavailable for this Windows test account")

        assertThrows(IOException::class.java) { DesktopSubscriptionStore(link).load() }
    }

    @Test
    fun `store limits POSIX credentials to the owner`() {
        val path = temp.resolve("subscriptions.json")
        DesktopSubscriptionStore(path).save(listOf(group()))
        val permissions = runCatching { Files.getPosixFilePermissions(path) }.getOrNull() ?: return

        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            permissions,
        )
        assertTrue(permissions.none { it.name.startsWith("GROUP_") || it.name.startsWith("OTHERS_") })
    }

    @Test
    fun `clean startup has no subscription source to refresh before user action`() = runBlocking {
        val path = temp.resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(path)

        val loaded = store.load()
        var refreshCalls = 0
        val due = dueDesktopSubscriptions(loaded, now = 2_000_000_000L)
        val refreshed = refreshDesktopSubscriptionBatch(due, 2_000_000_000L) { group, _ ->
            refreshCalls++
            group
        }

        assertEquals(emptyList<DesktopSubscriptionGroup>(), loaded)
        assertEquals(emptyList<DesktopSubscriptionGroup>(), due)
        assertEquals(emptyList<DesktopSubscriptionGroup>(), refreshed)
        assertEquals(0, refreshCalls)
        assertTrue(Files.notExists(path))

        val explicit = group()
        store.save(listOf(explicit))

        assertEquals(listOf(explicit), store.load())
    }

    @Test
    fun `missing store is empty but malformed and unsupported stores fail closed`() {
        val path = temp.resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(path)
        assertEquals(emptyList<DesktopSubscriptionGroup>(), store.load())

        listOf(
            "{", "[]", "{}", "{\"version\":2,\"groups\":[]}",
            "{\"version\":1,\"groups\":[],\"extra\":true}"
        ).forEach { contents ->
            Files.writeString(path, contents)
            assertThrows(IOException::class.java) { store.load() }
        }
    }

    @Test
    fun `load rejects invalid group shape fields and primitive types`() {
        val path = temp.resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(path)
        val mutations = listOf<(JSONObject) -> Unit>(
            { it.put("profiles", "wrong-type") },
            { it.put("newField", 1) },
            { it.put("autoUpdate", "true") },
            { it.put("userOrder", "zero") },
            { it.put("profiles", JSONArray().put("not-an-object")) },
            { it.put("profiles", JSONArray().put(JSONObject().put("id", "x"))) },
        )
        mutations.forEach { mutate ->
            writeOneGroup(path) { mutate(it) }
            assertThrows(IOException::class.java) { store.load() }
        }
    }

    @Test
    fun `load rejects duplicate ids invalid urls metadata and noncontiguous ordering`() {
        val path = temp.resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(path)
        writeGroups(path, listOf(groupJson(), groupJson().put("userOrder", 1)))
        val duplicateIdFailure = assertThrows(IOException::class.java) { store.load() }
        assertTrue(duplicateIdFailure.cause is IllegalArgumentException)

        writeGroups(path, listOf(groupJson(), groupJson().put("id", "subscription-b").put("userOrder", 2)))
        assertThrows(IOException::class.java) { store.load() }

        val invalidMutations = listOf<(JSONObject) -> Unit>(
            { it.put("id", "bad id") }, { it.put("name", " ") },
            { it.put("url", "file:///tmp/x") }, { it.put("url", "https://") },
            { it.put("autoUpdateDelayMinutes", 14) }, { it.put("lastUpdated", -1) },
            { it.put("lastRefreshErrorCode", "secret-error") }, { it.put("serverCount", -1) },
        )
        invalidMutations.forEach { mutate ->
            writeOneGroup(path, mutate)
            assertThrows(IOException::class.java) { store.load() }
        }
    }

    @Test
    fun `load sorts valid groups and tolerates absent nullable error code`() {
        val path = temp.resolve("subscriptions.json")
        val first = groupJson().put("id", "second").put("userOrder", 1)
        val second = groupJson().put("id", "first").put("userOrder", 0).put("lastRefreshErrorCode", JSONObject.NULL)
        writeGroups(path, listOf(first, second))

        assertEquals(listOf("first", "second"), DesktopSubscriptionStore(path).load().map { it.id })
    }

    @Test
    fun `save rejects duplicate ids invalid order and invalid group boundaries`() {
        val store = DesktopSubscriptionStore(temp.resolve("subscriptions.json"))
        assertThrows(IllegalArgumentException::class.java) { store.save(listOf(group(), group().copy(userOrder = 1))) }
        assertThrows(IllegalArgumentException::class.java) { store.save(listOf(group().copy(userOrder = 2))) }
        assertThrows(IllegalArgumentException::class.java) {
            store.save(listOf(group().copy(autoUpdateDelayMinutes = DesktopSubscriptionStore.MAX_UPDATE_MINUTES + 1)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.save(listOf(group().copy(profiles = listOf(profile(), profile()))))
        }
    }

    @Test
    fun `failed save validation preserves previously committed file`() {
        val path = temp.resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(path)
        store.save(listOf(group()))
        val before = Files.readString(path)

        assertThrows(IllegalArgumentException::class.java) {
            store.save(listOf(group().copy(url = "ftp://example.com")))
        }

        assertEquals(before, Files.readString(path))
        assertEquals(listOf(group()), store.load())
    }

    private fun writeOneGroup(path: Path, mutate: (JSONObject) -> Unit) {
        val group = groupJson()
        mutate(group)
        writeGroups(path, listOf(group))
    }

    private fun writeGroups(path: Path, groups: List<JSONObject>) {
        Files.writeString(
            path,
            JSONObject().put("version", DesktopSubscriptionStore.VERSION)
                .put("groups", JSONArray(groups)).toString()
        )
    }

    private fun groupJson(): JSONObject = JSONObject()
        .put("id", "subscription-a")
        .put("name", "Primary")
        .put("url", "https://example.com/subscription?token=secret")
        .put("allowInsecureTls", false)
        .put("autoUpdate", true)
        .put("autoUpdateDelayMinutes", 360)
        .put("lastUpdated", 0)
        .put("lastAttemptAt", 0)
        .put("lastRefreshErrorCode", JSONObject.NULL)
        .put("serverCount", 0)
        .put("bytesUsed", 0)
        .put("bytesRemaining", 0)
        .put("expiryDate", 0)
        .put("userOrder", 0)
        .put("profiles", JSONArray())

    private fun group(): DesktopSubscriptionGroup {
        val json = """
            {"log":{"level":"warn"},"inbounds":[{"type":"socks","listen":"127.0.0.1",
             "listen_port":10818}],"outbounds":[{"type":"vless","tag":"proxy","server":"node.example",
             "server_port":443,"uuid":"00000000-0000-4000-8000-000000000000"}]}
        """.trimIndent()
        return DesktopSubscriptionGroup(
            id = "subscription-a",
            name = "Primary",
            url = "https://example.com/subscription?token=secret",
            profiles = listOf(profile(json, "subscription-a")),
            serverCount = 1,
        )
    }

    private fun profile(
        profileJson: String = groupProfileJson(),
        groupId: String = "subscription-a",
    ): DesktopSubscriptionProfile =
        DesktopSubscriptionProfile(
            id = DesktopSubscriptionStore.profileId(groupId, profileJson),
            name = "Primary node",
            profileJson = profileJson,
        )

    private fun groupProfileJson(): String = """
        {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],
         "outbounds":[{"type":"vless","server":"node.example","server_port":443,
         "uuid":"00000000-0000-4000-8000-000000000000"}]}
    """.trimIndent()
}

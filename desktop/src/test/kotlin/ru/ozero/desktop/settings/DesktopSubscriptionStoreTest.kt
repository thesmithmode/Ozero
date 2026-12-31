package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class DesktopSubscriptionStoreTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `built in provenance round trips while legacy groups remain unmarked`() {
        val store = DesktopSubscriptionStore(temp.resolve("subscriptions.json"), DesktopProtectedStoreCodec(null))
        val legacy = group()
        store.save(listOf(legacy))
        assertEquals(null, store.load().single().builtinPresetKey)
        val marked = legacy.copy(builtinPresetKey = "builtin:singbox:one")
        store.save(listOf(marked))
        assertEquals(marked, store.load().single())
    }

    @Test
    fun `reading a legacy deletion marker persists its stable identity without adding a group`() {
        val path = temp.resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(path, DesktopProtectedStoreCodec(null))
        val preset = DesktopSingboxPresets.groups.first()
        val hash = requireNotNull(ru.ozero.singboxfmt.BuiltinSubscriptionPolicy.key(preset.url, listOf(preset.url)))
        val original = JSONObject().put("version", 1).put("groups", JSONArray())
            .put("presetKeys", JSONArray(listOf(hash)))
        store.restore(original.toString().toByteArray())
        assertEquals(setOf("builtin:${preset.provider}:${preset.id}"), store.loadPresetKeys())
        assertEquals(
            setOf("builtin:${preset.provider}:${preset.id}"), decodePresetKeys(JSONObject(Files.readString(path))),
        )
        assertEquals(emptyList<DesktopSubscriptionGroup>(), store.load())
    }

    @Test
    fun `size checks use one snapshot while saving still rejects corrupted disk data`() {
        val path = temp.resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(path)
        val groups = listOf(group())
        store.save(groups)
        val fits = store.sizeChecker()
        Files.writeString(path, "{broken")

        assertTrue(fits(groups))
        assertTrue(fits(groups))
        assertThrows(IOException::class.java) { store.save(groups) }
        assertEquals("{broken", Files.readString(path))
        assertThrows(IOException::class.java) { store.sizeChecker() }
    }

    @Test
    fun `candidate size checks the encoded aggregate limit without writing the store`() {
        val path = temp.resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(path)
        val id = DesktopSubscriptionStore.newGroupId()
        val base = """{"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],"outbounds":[""" +
            """{"type":"socks","server":"node.example","server_port":443}]}"""
        val profiles = (0 until 7).map { index ->
            val json = base + " ".repeat(1_900_000) + " ".repeat(index)
            DesktopSubscriptionProfile(DesktopSubscriptionStore.profileId(id, json), "Node $index", json)
        }
        val group = DesktopSubscriptionGroup(
            id = id,
            name = "Source",
            url = "https://example.test/sub",
            profiles = profiles,
        )

        assertTrue(store.canStore(listOf(group.copy(profiles = profiles.take(6)))))
        assertEquals(false, store.canStore(listOf(group)))
        assertEquals(false, Files.exists(path))
    }

    @Test
    fun `a source change retains only the saved hop label until it is no longer in the chain`() {
        val source = group().copy(builtinPresetKey = "builtin:singbox:one")
        val hop = source.profiles.single()
        val renamed = requireNotNull(updateDesktopSubscriptionSource(listOf(source), source.id, "Renamed", source.url))
        assertEquals(source.builtinPresetKey, renamed.builtinPresetKey)
        val edited = requireNotNull(
            updateDesktopSubscriptionSource(listOf(source), source.id, source.name, "https://new.example/list"),
        )
        val store = DesktopSubscriptionStore(temp.resolve("subscriptions.json"))
        store.save(listOf(edited.withPreviousChainNames(source, listOf(hop.id))))
        val saved = store.load().single()
        assertEquals(null, saved.builtinPresetKey)
        assertTrue(saved.profiles.isEmpty())
        assertEquals(mapOf(hop.id to hop.name), saved.unavailableChainNames)
        assertTrue(saved.withPreviousChainNames(saved, emptyList()).unavailableChainNames.isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            store.save(listOf(saved.copy(unavailableChainNames = mapOf(hop.id to ""))))
        }
        assertEquals(saved, store.load().single())
    }

    @Test
    fun `store atomically round trips subscription URL and generated profiles`() {
        val store = DesktopSubscriptionStore(temp.resolve("subscriptions.json"))
        val original = listOf(group())

        store.save(original)

        assertEquals(original, store.load())
    }

    @Test
    fun `partial refresh write preserves metadata and profiles after reopening`() {
        val path = temp.resolve("subscriptions.json")
        val codec = DesktopProtectedStoreCodec(null)
        val original = group()
        DesktopSubscriptionStore(path, codec).save(listOf(original))
        val before = Files.readAllBytes(path)
        val updated = original.copy(
            name = "Updated", lastUpdated = 42,
            profiles = listOf(profile(groupProfileJson().replace("node.example", "new-node.example"))),
        )
        val interrupted = DesktopSubscriptionStore(path, codec) { channel, contents ->
            val prefix = java.nio.ByteBuffer.wrap(contents, 0, contents.size / 2)
            while (prefix.hasRemaining()) channel.write(prefix)
            assertEquals(contents.size / 2, channel.position().toInt())
            throw IOException("Interrupted write")
        }

        assertThrows(IOException::class.java) { interrupted.save(listOf(updated)) }

        assertArrayEquals(before, Files.readAllBytes(path))
        assertEquals(listOf(original), DesktopSubscriptionStore(path, codec).load())
        Files.list(temp).use { assertEquals(listOf(path), it.toList()) }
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
    @EnabledOnOs(OS.WINDOWS)
    fun `Windows subscription writes and rollback keep the file private and usable`() {
        val path = temp.resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(path)
        val source = group()
        store.save(listOf(source))
        val initial = requireNotNull(store.snapshot())
        try {
            val updated = source.copy(name = "Updated")
            store.save(listOf(updated))
            DesktopPrivateFiles.requirePrivateOwnedFile(path)
            assertEquals(listOf(updated), store.load())
            store.restore(initial)
            DesktopPrivateFiles.requirePrivateOwnedFile(path)
            val owner = Files.getOwner(path)
            val acl = Files.getFileAttributeView(path, AclFileAttributeView::class.java).acl
            assertTrue(acl.any { it.type() == AclEntryType.ALLOW && it.principal() == owner })
            assertEquals(listOf(source), store.load())
        } finally {
            initial.fill(0)
        }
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
        val before = Files.readAllBytes(path)

        assertThrows(IllegalArgumentException::class.java) {
            store.save(listOf(group().copy(url = "ftp://example.com")))
        }

        assertArrayEquals(before, Files.readAllBytes(path))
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

    @Test
    fun `group and profile limits survive disk round trip at both ends of the update interval`() {
        val store = DesktopSubscriptionStore(temp.resolve("subscriptions.json"))
        val source = group()
        val prefix = "https://example.org/"
        val boundary = source.copy(
            name = "Я".repeat(DesktopSubscriptionStore.MAX_NAME_LENGTH),
            url = prefix + "x".repeat(DesktopSubscriptionStore.MAX_URL_LENGTH - prefix.length),
            profiles = listOf(
                source.profiles.single().copy(name = "Я".repeat(DesktopSubscriptionStore.MAX_PROFILE_NAME_LENGTH)),
            ),
            lastUpdated = Long.MAX_VALUE,
            lastAttemptAt = Long.MAX_VALUE,
            bytesUsed = Long.MAX_VALUE,
            bytesRemaining = Long.MAX_VALUE,
            expiryDate = Long.MAX_VALUE,
            serverCount = Int.MAX_VALUE,
            autoUpdateDelayMinutes = DesktopSubscriptionStore.MIN_UPDATE_MINUTES,
        )
        val other = boundary.copy(
            id = "b".repeat(64),
            userOrder = 1,
            autoUpdateDelayMinutes = DesktopSubscriptionStore.MAX_UPDATE_MINUTES,
            profiles = emptyList(),
            serverCount = 0,
        )
        store.save(listOf(other, boundary))
        assertEquals(listOf(boundary, other), store.load())
    }

    @Test
    fun `invalid metadata and mismatched profile identities cannot replace a committed group`() {
        val path = temp.resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(path)
        val original = group()
        val node = original.profiles.single()
        val oversized = "Я".repeat(DesktopSubscriptionStore.MAX_PROFILE_BYTES / 2) + "!"
        val invalidProfiles = listOf(
            node.copy(id = "invalid"),
            node.copy(id = DesktopSubscriptionStore.profileId("other", node.profileJson)),
            node.copy(name = " "),
            node.copy(name = "X".repeat(DesktopSubscriptionStore.MAX_PROFILE_NAME_LENGTH + 1)),
            profile(oversized),
        )
        val invalidGroups = listOf(
            original.copy(name = "X".repeat(DesktopSubscriptionStore.MAX_NAME_LENGTH + 1)),
            original.copy(url = "https://example.org/" + "x".repeat(DesktopSubscriptionStore.MAX_URL_LENGTH)),
            original.copy(lastAttemptAt = -1),
            original.copy(bytesUsed = -1),
            original.copy(bytesRemaining = -1),
            original.copy(expiryDate = -1),
            original.copy(profiles = List(DesktopSubscriptionStore.MAX_PROFILES_PER_GROUP + 1) { node }),
        ) + invalidProfiles.map { original.copy(profiles = listOf(it)) }
        store.save(listOf(original))
        val before = Files.readAllBytes(path)
        invalidGroups.forEachIndexed { index, candidate ->
            assertThrows(IllegalArgumentException::class.java, { store.save(listOf(candidate)) }, "case $index")
            assertArrayEquals(before, Files.readAllBytes(path), "case $index")
        }
        assertEquals(listOf(original), store.load())
    }

    @Test
    fun `rejected disk entries preserve their bytes and identify the malformed section`() {
        val path = temp.resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(path)
        val cases = listOf(
            groupJson().put("userOrder", -1) to "Subscription timestamps or order are invalid",
            groupJson().put("profiles", JSONArray().put(false)) to "Subscription profile is invalid",
            groupJson().put("profiles", JSONArray().put(JSONObject())) to "Subscription profile has unsupported fields",
        )
        cases.forEach { (entry, expected) ->
            writeGroups(path, listOf(entry))
            val before = Files.readString(path)
            val failure = assertThrows(IOException::class.java) { store.load() }
            assertEquals(expected, (failure.cause ?: failure).message)
            assertEquals(before, Files.readString(path))
        }
    }
}

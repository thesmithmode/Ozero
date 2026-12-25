package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopSubscriptionStoreCoverageMatrixTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `load rejects directories and oversized stores`() {
        val directory = temp.resolve("subscriptions-directory")
        Files.createDirectory(directory)
        assertThrows(IOException::class.java) { DesktopSubscriptionStore(directory).load() }

        val oversized = temp.resolve("oversized.json")
        Files.write(oversized, ByteArray(DesktopSubscriptionStore.MAX_STORE_BYTES.toInt() + 1))
        assertThrows(IOException::class.java) { DesktopSubscriptionStore(oversized).load() }
    }

    @Test
    fun `load rejects subscription and profile collection limit overflow`() {
        val path = temp.resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(path)
        val tooManyGroups = JSONArray().also { groups ->
            repeat(DesktopSubscriptionStore.MAX_GROUPS + 1) { index ->
                groups.put(groupJson(id = "subscription-$index", order = index))
            }
        }
        writeGroups(path, tooManyGroups)
        assertThrows(IOException::class.java) { store.load() }

        val tooManyProfiles = JSONArray().also { profiles ->
            repeat(DesktopSubscriptionStore.MAX_PROFILES_PER_GROUP + 1) { profiles.put(JSONObject()) }
        }
        writeGroups(path, JSONArray().put(groupJson().put("profiles", tooManyProfiles)))
        assertThrows(IOException::class.java) { store.load() }
    }

    @Test
    fun `load requires every persisted numeric field to have the correct primitive type`() {
        val path = temp.resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(path)
        listOf<(JSONObject) -> Unit>(
            { it.put("lastAttemptAt", "0") },
            { it.put("bytesUsed", "0") },
            { it.put("bytesRemaining", JSONObject.NULL) },
            { it.put("expiryDate", "0") },
        ).forEach { mutation ->
            val group = groupJson()
            mutation(group)
            writeGroups(path, JSONArray().put(group))
            assertThrows(IOException::class.java) { store.load() }
        }
    }

    @Test
    fun `load rejects fractional and out of range integer fields`() {
        val path = temp.resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(path)
        listOf<(JSONObject) -> Unit>(
            { it.put("autoUpdateDelayMinutes", 15.5) },
            { it.put("userOrder", Int.MAX_VALUE.toLong() + 1) },
            { it.put("lastUpdated", 0.5) },
            { it.put("bytesUsed", 1.0e30) },
        ).forEach { mutation ->
            val group = groupJson()
            mutation(group)
            writeGroups(path, JSONArray().put(group))
            assertThrows(IOException::class.java) { store.load() }
        }
    }

    @Test
    fun `load rejects a fractional schema version`() {
        val path = temp.resolve("subscriptions.json")
        Files.writeString(
            path,
            JSONObject()
                .put("version", DesktopSubscriptionStore.VERSION + 0.5)
                .put("groups", JSONArray())
                .toString(),
        )

        assertThrows(IOException::class.java) { DesktopSubscriptionStore(path).load() }
    }

    @Test
    fun `load accepts mathematically integral decimal and exponent encodings`() {
        val path = temp.resolve("subscriptions.json")
        val encodedGroup = groupJson().toString()
            .replace("\"autoUpdateDelayMinutes\":360", "\"autoUpdateDelayMinutes\":1.5e1")
            .replace("\"lastUpdated\":0", "\"lastUpdated\":1.0")
            .replace("\"lastAttemptAt\":0", "\"lastAttemptAt\":1e2")
        writeRawGroup(path, encodedGroup, version = "1.0")

        val loaded = DesktopSubscriptionStore(path).load().single()
        assertEquals(15, loaded.autoUpdateDelayMinutes)
        assertEquals(1L, loaded.lastUpdated)
        assertEquals(100L, loaded.lastAttemptAt)
    }

    @Test
    fun `load rejects integer literals and exponents outside long range`() {
        val path = temp.resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(path)
        listOf(
            "9223372036854775808",
            "1e1000",
            "9.223372036854776e18",
        ).forEach { number ->
            val encodedGroup = groupJson().toString().replace("\"lastAttemptAt\":0", "\"lastAttemptAt\":$number")
            writeRawGroup(path, encodedGroup)
            assertThrows(IOException::class.java) { store.load() }
        }
    }

    @Test
    fun `load rejects profile fields outside the persisted schema`() {
        val path = temp.resolve("subscriptions.json")
        val profile = JSONObject()
            .put("id", "a".repeat(64))
            .put("name", "Server")
            .put("profileJson", "{}")
            .put("privateKey", "must not be accepted")
        val group = groupJson().put("profiles", JSONArray().put(profile))
        writeGroups(path, JSONArray().put(group))

        assertThrows(IOException::class.java) { DesktopSubscriptionStore(path).load() }
    }

    @Test
    fun `load fails closed for corrupt persistence and does not replace it`() {
        val path = temp.resolve("subscriptions.json")
        val corruptContents = listOf(
            "{\"version\":1,\"groups\":null}",
            "{\"version\":1,\"groups\":[null]}",
            "{\"version\":1,\"groups\":[{}]}",
        )

        corruptContents.forEach { contents ->
            Files.writeString(path, contents)
            assertThrows(IOException::class.java) { DesktopSubscriptionStore(path).load() }
            assertEquals(contents, Files.readString(path))
        }
    }

    @Test
    fun `HTTP authorization refresh failure metadata survives store round trip`() = runBlocking {
        val original = validGroup().copy(
            lastUpdated = 100L,
            lastAttemptAt = 200L,
            serverCount = 1,
            bytesUsed = 5L,
            bytesRemaining = 10L,
            expiryDate = 300L,
            lastRefreshErrorCode = "http",
        )
        val failed = refreshDesktopSubscriptionBatch(listOf(original), attemptedAt = 400L) { _, _ ->
            throw DesktopSubscriptionRefreshException("http", "authorization failed")
        }.single()
        val store = DesktopSubscriptionStore(temp.resolve("subscriptions.json"))

        store.save(listOf(failed))

        val restored = store.load().single()
        assertEquals(failed, restored)
        assertEquals(100L, restored.lastUpdated)
        assertEquals(400L, restored.lastAttemptAt)
        assertEquals("http", restored.lastRefreshErrorCode)
    }

    @Test
    fun `backup validation shares store constraints without writing files`() {
        val path = temp.resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(path)

        store.validateForBackup(emptyList())
        store.validateForBackup(listOf(validGroup()))
        assertFalse(Files.exists(path))

        assertThrows(IllegalArgumentException::class.java) {
            store.validateForBackup(listOf(validGroup().copy(lastRefreshErrorCode = "unrecognized")))
        }
        assertTrue(Files.notExists(path))
    }

    @Test
    fun `profile identifiers are deterministic and scoped to the subscription`() {
        val json = "{\"outbounds\":[]}"
        val first = DesktopSubscriptionStore.profileId("primary", json)

        assertEquals("f20116b978d77132e1ce63c3e38aa9f53404a3aeb2e5e6d5f8e6ac2a4d1e4fc2", first)
        assertEquals(64, first.length)
        assertTrue(DesktopSubscriptionStore.HEX_256.matches(first))
        assertEquals(first, DesktopSubscriptionStore.profileId("primary", json))
        assertFalse(first == DesktopSubscriptionStore.profileId("secondary", json))
        assertFalse(first == DesktopSubscriptionStore.profileId("primary", json + " "))
        assertTrue(DesktopSubscriptionStore.ID.matches(DesktopSubscriptionStore.newGroupId()))
    }

    private fun writeGroups(path: Path, groups: JSONArray) {
        Files.writeString(
            path,
            JSONObject()
                .put("version", DesktopSubscriptionStore.VERSION)
                .put("groups", groups)
                .toString(),
        )
    }

    private fun writeRawGroup(path: Path, group: String, version: String = "1") {
        Files.writeString(path, "{\"version\":$version,\"groups\":[$group]}")
    }

    private fun groupJson(id: String = "subscription-a", order: Int = 0) = JSONObject()
        .put("id", id)
        .put("name", "Primary")
        .put("url", "https://example.com/subscription")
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
        .put("userOrder", order)
        .put("profiles", JSONArray())

    private fun validGroup() = DesktopSubscriptionGroup(
        id = "subscription-a",
        name = "Primary",
        url = "https://example.com/subscription",
    )
}

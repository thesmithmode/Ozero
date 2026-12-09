package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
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
    fun `a clean store stays empty until a subscription is explicitly saved`() {
        val store = DesktopSubscriptionStore(temp.resolve("subscriptions.json"))

        assertEquals(emptyList<DesktopSubscriptionGroup>(), store.load())
        assertTrue(Files.notExists(temp.resolve("subscriptions.json")))

        val explicit = group()
        store.save(listOf(explicit))

        assertEquals(listOf(explicit), store.load())
    }

    @Test
    fun `clean store seeds presets once and repeated launches do not duplicate them`() {
        val path = temp.resolve("subscriptions.json")
        val presets = listOf(DesktopSubscriptionPreset("Preset", "https://preset.example/sub"))

        val firstLaunch = DesktopSubscriptionStore(path).loadWithPresets(presets)
        val secondLaunch = DesktopSubscriptionStore(path).loadWithPresets(presets)

        assertEquals(1, firstLaunch.size)
        assertEquals(firstLaunch, secondLaunch)
        assertTrue(Files.exists(path))
    }

    @Test
    fun `preset seeding preserves user groups renamed presets and selected profile state`() {
        val path = temp.resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(path)
        val originalPreset = DesktopSubscriptionGroup(
            id = "saved-preset",
            name = "My renamed preset",
            url = "https://preset.example/sub",
            autoUpdate = false,
            lastUpdated = 1234,
            userOrder = 1,
            profiles = listOf(profile(groupId = "saved-preset")),
        )
        val userGroup = group().copy(
            id = "user-config",
            userOrder = 0,
            profiles = listOf(profile(groupId = "user-config")),
        )
        store.save(listOf(userGroup, originalPreset))

        val loaded = store.loadWithPresets(
            listOf(DesktopSubscriptionPreset("Preset", "https://preset.example/sub")),
        )

        assertEquals(listOf(userGroup, originalPreset), loaded)
        assertEquals(originalPreset, store.load().last())
    }

    @Test
    fun `adding a missing preset merges it after an existing unrelated user group`() {
        val path = temp.resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(path)
        val userGroup = group()
        store.save(listOf(userGroup))

        val loaded = store.loadWithPresets(
            listOf(DesktopSubscriptionPreset("Preset", "https://preset.example/sub")),
        )

        assertEquals(userGroup, loaded.first())
        assertEquals("Preset", loaded.last().name)
        assertEquals(listOf(userGroup, loaded.last()), store.load())
    }

    @Test
    fun `malformed saved data is not replaced by preset seeding`() {
        val path = temp.resolve("subscriptions.json")
        val malformed = "{broken"
        Files.writeString(path, malformed)
        val store = DesktopSubscriptionStore(path)

        assertThrows(IOException::class.java) {
            store.loadWithPresets(listOf(DesktopSubscriptionPreset("Preset", "https://preset.example/sub")))
        }
        assertEquals(malformed, Files.readString(path))
    }

    @Test
    fun `packaged canonical preset resource contains a preset`() {
        val presets = loadDesktopSubscriptionPresets()

        assertTrue(presets.isNotEmpty())
        assertTrue(presets.all { it.name.isNotBlank() && it.url.isNotBlank() })
    }

    @Test
    fun `preset seeding keeps an unrelated user group and leaves store intact at group limit`() {
        val path = temp.resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(path)
        val groups = (0 until DesktopSubscriptionStore.MAX_GROUPS).map { index ->
            DesktopSubscriptionGroup(
                id = "saved-$index",
                name = "Saved $index",
                url = "https://saved.example/$index",
                userOrder = index,
            )
        }
        store.save(groups)
        val before = Files.readAllBytes(path)

        assertThrows(IllegalArgumentException::class.java) {
            store.addMissingPresets(
                groups,
                listOf(DesktopSubscriptionPreset("Preset", "https://preset.example/sub")),
            )
        }

        assertEquals(groups, store.load())
        assertTrue(before.contentEquals(Files.readAllBytes(path)))
    }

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

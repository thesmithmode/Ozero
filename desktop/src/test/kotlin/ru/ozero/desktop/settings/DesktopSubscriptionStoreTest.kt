package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import kotlinx.coroutines.runBlocking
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

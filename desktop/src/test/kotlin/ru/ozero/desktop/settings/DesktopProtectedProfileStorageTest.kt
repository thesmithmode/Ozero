package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.urnetwork.UrnetworkDataProtector

class DesktopProtectedProfileStorageTest {
    @TempDir lateinit var directory: Path

    private val protector = object : UrnetworkDataProtector {
        override fun protect(value: ByteArray) = value.reversedArray()
        override fun unprotect(value: ByteArray) = value.reversedArray()
    }
    private val unavailable = object : UrnetworkDataProtector {
        override fun protect(value: ByteArray): ByteArray = throw IOException("unavailable")
        override fun unprotect(value: ByteArray): ByteArray = throw IOException("unavailable")
    }
    private val profile = """{"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],""" +
        """"outbounds":[{"type":"shadowsocks","server":"host.example","server_port":443,""" +
        """"password":"profile-secret"}]}"""

    @Test
    fun `legacy local profile migrates and snapshots do not expose credentials`() {
        val path = directory.resolve("local.json")
        Files.writeString(path, profile)
        DesktopPrivateFiles.secureOwnedFile(path)
        val store = DesktopSingboxProfileStore(path, DesktopProtectedStoreCodec(protector))
        assertEquals(profile, store.load()?.sourceJson)
        val encrypted = Files.readAllBytes(path)
        assertFalse(encrypted.toString(Charsets.UTF_8).contains("profile-secret"))
        val snapshot = checkNotNull(store.snapshot())
        assertArrayEquals(encrypted, snapshot)
        store.save(null)
        store.restore(snapshot)
        assertArrayEquals(encrypted, Files.readAllBytes(path))
        assertEquals(profile, store.load()?.sourceJson)
    }

    @Test
    fun `legacy subscription and all profile fields migrate without changing backup values`() {
        val path = directory.resolve("subscriptions.json")
        val group = DesktopSubscriptionGroup(id = "a", name = "group", url = "https://example.org/?token=url-secret")
        DesktopSubscriptionStore(path, DesktopProtectedStoreCodec(null)).save(listOf(group))
        val store = DesktopSubscriptionStore(path, DesktopProtectedStoreCodec(protector))
        assertEquals(listOf(group), store.load())
        val encrypted = Files.readAllBytes(path)
        assertFalse(encrypted.toString(Charsets.UTF_8).contains("url-secret"))
        val snapshot = checkNotNull(store.snapshot())
        store.save(emptyList())
        store.restore(snapshot)
        assertArrayEquals(encrypted, Files.readAllBytes(path))
        assertEquals(listOf(group), store.load())
    }

    @Test
    fun `protected snapshots compare with unchanged profile without a replacement`() {
        val store = DesktopSingboxProfileStore(directory.resolve("local.json"), DesktopProtectedStoreCodec(protector))
        val parsed = SingboxDesktopProfile.parse(profile)
        store.save(parsed)
        val snapshot = checkNotNull(store.snapshot())
        assertTrue(store.snapshotMatches(snapshot, parsed.sourceJson.toByteArray()))
        assertFalse(store.snapshotMatches(snapshot, "different".toByteArray()))
    }

    @Test
    fun `enterprise and psiphon credentials are protected in profile catalogues`() {
        val examples = listOf(
            """{"endpoints":[{"type":"ikev2-client","server":"1.1.1.1","server_port":500,"remote_id":"vpn.example.org","username":"alice","password":"private-token"}]}""",
            """{"endpoints":[{"type":"openconnect","server":"https://1.1.1.1:443","tls":{"server_name":"vpn.example.org"},"username":"alice","password":"private-token"}]}""",
            """{"type":"psiphon","PropagationChannelId":"private-token","SponsorId":"sponsor","TargetServerEntry":"${"ab".repeat(16)}"}""",
        )
        for (text in examples) {
            val parsed = SingboxDesktopProfile.parse(text)
            val id = "manual"
            val node = DesktopSubscriptionProfile(
                DesktopSubscriptionStore.profileId(id, parsed.sourceJson), "Node", parsed.sourceJson,
            )
            val group = DesktopSubscriptionGroup(
                id = id, name = "Manual", url = "", autoUpdate = false, profiles = listOf(node),
            )
            val path = directory.resolve("catalog.json")
            val store = DesktopSubscriptionStore(path, DesktopProtectedStoreCodec(protector))
            store.save(listOf(group))
            assertFalse(Files.readString(path).contains("private-token"))
            assertEquals(listOf(group), store.load())
        }
    }

    @Test
    fun `short psiphon server entry is rejected`() {
        val invalid = """{"type":"psiphon","PropagationChannelId":"private-token",""" +
            """"SponsorId":"sponsor","TargetServerEntry":"abcd"}"""
        assertThrows(IllegalArgumentException::class.java) { SingboxDesktopProfile.parse(invalid) }
    }

    @Test
    fun `portable backup uses decoded values and can restore into a different protector`() {
        val source = DesktopSingboxProfileStore(directory.resolve("source.json"), DesktopProtectedStoreCodec(protector))
        val groups = DesktopSubscriptionStore(
            directory.resolve("source-groups.json"), DesktopProtectedStoreCodec(protector),
        )
        val group = DesktopSubscriptionGroup("sub", "Source", "https://example.org/?token=url-secret")
        source.save(SingboxDesktopProfile.parse(profile))
        groups.save(listOf(group))
        val data = DesktopBackupData(
            DesktopUserPreferences(), emptyList(), localSingboxProfileJson = source.load()?.sourceJson,
            subscriptionGroups = groups.load(),
        )
        val password = "portable-password".toCharArray()
        val restored = DesktopBackupArchive.decrypt(DesktopBackupArchive.encrypt(data, password), password)
        val destination = DesktopSingboxProfileStore(
            directory.resolve("destination.json"), DesktopProtectedStoreCodec(null),
        )
        destination.save(SingboxDesktopProfile.parse(checkNotNull(restored.localSingboxProfileJson)))
        assertEquals(profile, destination.load()?.sourceJson)
        assertEquals(listOf(group), restored.subscriptionGroups)
    }

    @Test
    fun `unavailable platform cannot downgrade an existing protected file`() {
        val path = directory.resolve("local.json")
        DesktopSingboxProfileStore(path, DesktopProtectedStoreCodec(protector))
            .save(SingboxDesktopProfile.parse(profile))
        val encrypted = Files.readAllBytes(path)
        val noBackend = DesktopSingboxProfileStore(path, DesktopProtectedStoreCodec(null))
        assertThrows(IOException::class.java) { noBackend.load() }
        assertThrows(IOException::class.java) { noBackend.save(SingboxDesktopProfile.parse(profile)) }
        assertArrayEquals(encrypted, Files.readAllBytes(path))
        noBackend.restore(encrypted)
        assertArrayEquals(encrypted, Files.readAllBytes(path))
    }

    @Test
    fun `explicit recovery can replace an oversized legacy file`() {
        val localPath = directory.resolve("oversized-local.json")
        Files.write(localPath, ByteArray(2 * 1024 * 1024 + 1))
        DesktopPrivateFiles.secureOwnedFile(localPath)
        val local = DesktopSingboxProfileStore(localPath, DesktopProtectedStoreCodec(null))
        assertEquals(
            "Stored sing-box profile exceeds the size limit",
            assertThrows(IOException::class.java) { local.load() }.message,
        )
        local.save(SingboxDesktopProfile.parse(profile))
        assertEquals(profile, local.load()?.sourceJson)

        val subscriptionPath = directory.resolve("oversized-subscriptions.json")
        val oversized = ByteArray(DesktopSubscriptionStore.MAX_STORE_BYTES.toInt() + 1)
        Files.write(subscriptionPath, oversized)
        DesktopPrivateFiles.secureOwnedFile(subscriptionPath)
        val subscriptions = DesktopSubscriptionStore(subscriptionPath, DesktopProtectedStoreCodec(null))
        val group = DesktopSubscriptionGroup("sub", "Source", "https://example.org/")
        assertEquals(
            "Desktop subscription store exceeds the size limit",
            assertThrows(IOException::class.java) { subscriptions.save(listOf(group)) }.message,
        )
        assertArrayEquals(oversized, Files.readAllBytes(subscriptionPath))
        subscriptions.saveForRestore(listOf(group))
        assertEquals(listOf(group), subscriptions.load())
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `profile recovery rejects files with broad permissions`() {
        val path = directory.resolve("unsafe-local.json")
        val original = ByteArray(2 * 1024 * 1024 + 1)
        Files.write(path, original)
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r--r--"))
        val store = DesktopSingboxProfileStore(path, DesktopProtectedStoreCodec(null))
        assertEquals(
            "Private file permissions are too broad",
            assertThrows(IOException::class.java) { store.save(SingboxDesktopProfile.parse(profile)) }.message,
        )
        assertArrayEquals(original, Files.readAllBytes(path))
    }

    @Test
    fun `unavailable platform preserves an encrypted subscription catalogue`() {
        val path = directory.resolve("subscriptions.json")
        val original = DesktopSubscriptionGroup("sub", "Source", "https://example.org/?token=url-secret")
        DesktopSubscriptionStore(path, DesktopProtectedStoreCodec(protector)).save(listOf(original))
        val encrypted = Files.readAllBytes(path)
        val noBackend = DesktopSubscriptionStore(path, DesktopProtectedStoreCodec(null))
        assertThrows(IOException::class.java) { noBackend.load() }
        assertThrows(IOException::class.java) { noBackend.save(listOf(original)) }
        assertArrayEquals(encrypted, Files.readAllBytes(path))
        noBackend.restore(encrypted)
        assertArrayEquals(encrypted, Files.readAllBytes(path))
    }

    @Test
    fun `unavailable protector cannot read or overwrite protected profile during recovery`() {
        val path = directory.resolve("local.json")
        val store = DesktopSingboxProfileStore(path, DesktopProtectedStoreCodec(protector))
        store.save(SingboxDesktopProfile.parse(profile))
        val encrypted = Files.readAllBytes(path)
        val broken = DesktopSingboxProfileStore(path, DesktopProtectedStoreCodec(unavailable))
        assertThrows(IOException::class.java) { broken.load() }
        assertThrows(IOException::class.java) { broken.save(SingboxDesktopProfile.parse(profile)) }
        assertArrayEquals(encrypted, Files.readAllBytes(path))
        broken.restore(encrypted)
        assertArrayEquals(encrypted, Files.readAllBytes(path))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `actual Windows DPAPI binds both stores and preserves round trips`() {
        val profilePath = directory.resolve("profile-win.json")
        val profileStore = DesktopSingboxProfileStore(profilePath)
        profileStore.save(SingboxDesktopProfile.parse(profile))
        assertFalse(Files.readAllBytes(profilePath).toString(Charsets.ISO_8859_1).contains("profile-secret"))
        assertEquals(profile, profileStore.load()?.sourceJson)
        val group = DesktopSubscriptionGroup("sub", "Source", "https://example.org/?token=url-secret")
        val subscriptionPath = directory.resolve("subscriptions-win.json")
        val subscriptions = DesktopSubscriptionStore(subscriptionPath)
        subscriptions.save(listOf(group))
        assertFalse(Files.readAllBytes(subscriptionPath).toString(Charsets.ISO_8859_1).contains("url-secret"))
        assertEquals(listOf(group), subscriptions.load())
    }

    @Test
    fun `legacy snapshot is protected before entering rollback journal`() {
        val path = directory.resolve("local.json")
        Files.writeString(path, profile)
        DesktopPrivateFiles.secureOwnedFile(path)
        val store = DesktopSingboxProfileStore(path, DesktopProtectedStoreCodec(protector))
        val snapshot = checkNotNull(store.snapshot())
        assertFalse(snapshot.toString(Charsets.UTF_8).contains("profile-secret"))
        store.restore(snapshot)
        assertEquals(profile, store.load()?.sourceJson)
    }
}

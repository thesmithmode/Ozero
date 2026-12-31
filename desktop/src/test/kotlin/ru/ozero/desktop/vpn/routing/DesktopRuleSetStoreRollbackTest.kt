package ru.ozero.desktop.vpn.routing

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RuleSetCatalog

class DesktopRuleSetStoreRollbackTest : DesktopRuleSetStoreFixture() {
    @Test
    fun `failed metadata publication never exposes an uncommitted remote version`() {
        var payload = "SRSold"
        val store = store({ _, _ -> payload.toByteArray() })
        assertTrue(store.updateMissingRemote(listOf(remote)).failed.isEmpty())
        val original = checkNotNull(store.remotePath(remote))
        val unrelated = Files.writeString(store.cacheDirectory.resolve("remote-unrelated.srs"), "SRSother")
        val before = Files.newDirectoryStream(store.cacheDirectory, "remote-*.srs").use { it.toSet() }
        val state = store.cacheDirectory.resolve("state.json")
        val originalState = Files.readString(state)
        Files.delete(state)
        Files.createDirectory(state)
        val marker = Files.writeString(state.resolve("occupied"), "keep")
        try {
            payload = "SRSnew"
            assertThrows(IOException::class.java) { store.updateMissingRemote(listOf(remote)) }
            assertNull(store.remotePath(remote))
            assertEquals("SRSold", Files.readString(Path.of(original)))
            assertEquals("SRSother", Files.readString(unrelated))
            assertEquals(before, Files.newDirectoryStream(store.cacheDirectory, "remote-*.srs").use { it.toSet() })
        } finally {
            Files.delete(marker)
            Files.delete(state)
            Files.writeString(state, originalState)
        }
        assertEquals(original, store.remotePath(remote))
    }

    @Test
    fun `failed metadata publication preserves a remote version that already existed`() {
        var payload = "SRSold"
        val store = store({ _, _ -> payload.toByteArray() })
        store.updateMissingRemote(listOf(remote))
        val state = store.cacheDirectory.resolve("state.json")
        val originalState = Files.readString(state)
        payload = "SRSnew"
        store.updateMissingRemote(listOf(remote))
        val existing = Path.of(checkNotNull(store.remotePath(remote)))
        Files.writeString(state, originalState)
        Files.delete(state)
        Files.createDirectory(state)
        val marker = Files.writeString(state.resolve("occupied"), "keep")
        try {
            assertThrows(IOException::class.java) { store.updateMissingRemote(listOf(remote)) }
            assertEquals("SRSnew", Files.readString(existing))
        } finally {
            Files.delete(marker)
            Files.delete(state)
            Files.writeString(state, originalState)
        }
        assertEquals("SRSold", Files.readString(Path.of(checkNotNull(store.remotePath(remote)))))
    }

    @Test
    fun `failed catalog replacement preserves other successful updates`() {
        val entries = RuleSetCatalog.bundled.take(2)
        assertEquals(2, entries.size)
        val directory = root.resolve("ozero/rulesets")
        Files.createDirectories(directory)
        Files.writeString(directory.resolve(entries[0].cacheFileName), "SRSold")
        val store = DesktopRuleSetStore(
            directory, bundledDirectory = null, resourceReader = { null },
            fetcher = { _, _ -> "SRSnew".toByteArray() }, validatorFactory = { RuleSetValidator {} },
            ruleSetMove = { source, target ->
                if (target.fileName.toString() == entries[0].cacheFileName &&
                    source.fileName.toString().startsWith(".rule-set-") &&
                    !source.fileName.toString().startsWith(".rule-set-restore-")
                ) {
                    throw IOException("replacement refused")
                }
                moveRuleSetFile(source, target)
            },
        )
        val report = store.update(RoutingConfig())
        assertTrue(report.failed.containsKey(entries[0].cacheFileName))
        assertTrue(report.updated.contains(entries[1].cacheFileName))
        assertEquals("SRSold", Files.readString(directory.resolve(entries[0].cacheFileName)))
        assertEquals("SRSnew", Files.readString(directory.resolve(entries[1].cacheFileName)))
    }

    @Test
    fun `failed remote replacement preserves other successful updates`() {
        fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val directory = root.resolve("ozero/rulesets")
        Files.createDirectories(directory)
        val name = DesktopRuleSetStore.remoteFileName(remote)
        val contentHash = hash("SRSnew")
        val blocked = directory.resolve("remote-${hash("$name:$contentHash")}.srs")
        Files.createDirectory(blocked)
        val other = remote.copy(id = "other", url = "https://example.com/other.srs")
        val store = DesktopRuleSetStore(
            directory, bundledDirectory = null, resourceReader = { null },
            fetcher = { _, _ -> "SRSnew".toByteArray() }, validatorFactory = { RuleSetValidator {} },
        )
        val report = store.updateMissingRemote(listOf(remote, other))
        assertTrue(report.failed.containsKey(name))
        assertTrue(report.updated.contains(DesktopRuleSetStore.remoteFileName(other)))
        assertTrue(Files.isDirectory(blocked))
        assertEquals("SRSnew", Files.readString(Path.of(checkNotNull(store.remotePath(other)))))
    }

    @Test
    fun `failed metadata publication rolls back catalog and remote updates together`() {
        val entry = RuleSetCatalog.bundled.first()
        val directory = root.resolve("ozero/rulesets")
        Files.createDirectories(directory)
        val catalog = Files.writeString(directory.resolve(entry.cacheFileName), "SRSold")
        val unrelated = Files.writeString(directory.resolve("remote-unrelated.srs"), "SRSother")
        val state = Files.createDirectory(directory.resolve("state.json"))
        Files.writeString(state.resolve("occupied"), "keep")
        val store = DesktopRuleSetStore(
            directory, bundledDirectory = null, resourceReader = { null },
            fetcher = { _, _ -> "SRSnew".toByteArray() }, validatorFactory = { RuleSetValidator {} },
        )
        assertThrows(IOException::class.java) { store.update(config) }
        assertEquals("SRSold", Files.readString(catalog))
        assertEquals("SRSother", Files.readString(unrelated))
        assertEquals(setOf(unrelated), Files.newDirectoryStream(directory, "remote-*.srs").use { it.toSet() })
    }
}

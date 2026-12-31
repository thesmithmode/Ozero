package ru.ozero.desktop.vpn.routing

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RuleSetCatalog

class DesktopCatalogRecoveryTest {
    @TempDir
    lateinit var root: Path
    private val cache get() = root.resolve("ozero/rulesets")
    private val entry = RuleSetCatalog.bundled.first()

    @Test
    fun `a committed digest wins over a leftover rollback file`() {
        Files.createDirectories(cache)
        val target = cache.resolve(entry.cacheFileName)
        Files.writeString(target, "SRScommitted")
        val hash = MessageDigest.getInstance("SHA-256").digest("SRScommitted".toByteArray())
            .joinToString("") { "%02x".format(it) }
        Files.writeString(
            cache.resolve("state.json"),
            JSONObject().put("files", JSONObject().put(entry.cacheFileName, JSONObject().put("sha256", hash)))
                .toString(),
        )
        val name = MessageDigest.getInstance("SHA-256").digest(entry.cacheFileName.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val backup = Files.writeString(cache.resolve("rollback-$name.srs"), "SRSold")
        val store = DesktopRuleSetStore(cache, bundledDirectory = null, resourceReader = { null })
        assertEquals("SRScommitted", Files.readString(Path.of(checkNotNull(store.catalogPath(entry)))))
        assertTrue(Files.notExists(backup))
    }

    @Test
    fun `unreadable metadata leaves pending recovery untouched`() {
        Files.createDirectories(cache)
        val target = Files.writeString(cache.resolve(entry.cacheFileName), "SRSnew")
        val name = MessageDigest.getInstance("SHA-256").digest(entry.cacheFileName.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val backup = Files.writeString(cache.resolve("rollback-$name.srs"), "SRSold")
        val state = Files.createDirectory(cache.resolve("state.json"))
        val store = DesktopRuleSetStore(cache, bundledDirectory = null, resourceReader = { null })
        assertThrows(IOException::class.java) { store.catalogPath(entry) }
        assertEquals("SRSnew", Files.readString(target))
        assertEquals("SRSold", Files.readString(backup))
        Files.delete(state)
        assertEquals("SRSold", Files.readString(Path.of(checkNotNull(store.catalogPath(entry)))))
    }

    @Test
    fun `invalid metadata structure leaves pending recovery untouched`() {
        Files.createDirectories(cache)
        val target = Files.writeString(cache.resolve(entry.cacheFileName), "SRSnew")
        val name = MessageDigest.getInstance("SHA-256").digest(entry.cacheFileName.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val backup = Files.writeString(cache.resolve("rollback-$name.srs"), "SRSold")
        Files.writeString(cache.resolve("state.json"), "{\"files\":42}")
        val store = DesktopRuleSetStore(cache, bundledDirectory = null, resourceReader = { null })
        assertThrows(IOException::class.java) { store.catalogPath(entry) }
        assertEquals("SRSnew", Files.readString(target))
        assertEquals("SRSold", Files.readString(backup))
    }

    @Test
    fun `failed publication and repeated failed recovery preserve legacy and digested caches across restart`() {
        for (digested in listOf(false, true)) {
            val directory = cache.resolve(if (digested) "with-digest" else "legacy").resolve("ozero/rulesets")
            Files.createDirectories(directory)
            val target = directory.resolve(entry.cacheFileName)
            Files.writeString(target, "SRSold")
            val metadata = JSONObject()
            if (digested) {
                val hash = MessageDigest.getInstance("SHA-256").digest("SRSold".toByteArray())
                    .joinToString("") { "%02x".format(it) }
                metadata.put("sha256", hash).put("validated", true)
            }
            val state = JSONObject().put("files", JSONObject().put(entry.cacheFileName, metadata)).toString()
            Files.writeString(directory.resolve("state.json"), state)
            var refuseRecovery = true
            var refusePublication = true
            val move: (Path, Path) -> Unit = { source, destination ->
                if (refuseRecovery && source.fileName.toString().startsWith(".rule-set-restore-")) {
                    throw IOException("restore refused")
                }
                if (refusePublication && source.fileName.toString().startsWith(".rule-set-") && destination == target) {
                    refusePublication = false
                    moveRuleSetFile(source, destination)
                    throw IOException("publication refused")
                }
                moveRuleSetFile(source, destination)
            }
            fun store() = DesktopRuleSetStore(
                cacheDirectory = directory,
                bundledDirectory = null,
                fetcher = { url, _ -> if (url == entry.url) "SRSnew".toByteArray() else throw IOException("unused") },
                validatorFactory = { RuleSetValidator {} },
                resourceReader = { null },
                ruleSetMove = move,
            )
            val failure = assertThrows(IOException::class.java) { store().update(RoutingConfig()) }
            assertTrue(failure.suppressed.any { it.message == "restore refused" })
            assertEquals(state, Files.readString(directory.resolve("state.json")))
            assertThrows(IOException::class.java) { store().update(RoutingConfig()) }
            assertEquals(state, Files.readString(directory.resolve("state.json")))
            refuseRecovery = false
            val reopened = store()
            assertEquals("SRSold", Files.readString(Path.of(checkNotNull(reopened.catalogPath(entry)))))
            assertEquals(state, Files.readString(directory.resolve("state.json")))
            assertTrue(entry.cacheFileName in reopened.update(RoutingConfig()).updated)
            assertEquals("SRSnew", Files.readString(Path.of(checkNotNull(reopened.catalogPath(entry)))))
        }
    }
}

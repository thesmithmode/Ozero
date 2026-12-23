package ru.ozero.desktop.vpn.routing

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RuleSetCatalog

class DesktopRuleSetCacheRecoveryTest {
    @TempDir
    lateinit var root: Path

    private val config = RoutingConfig()
    private val entry = RuleSetCatalog.bundled.first()
    private val cache get() = root.resolve("ozero/rulesets")
    private val target get() = cache.resolve(entry.cacheFileName)

    @Test
    fun `catalog files without cache metadata stay available with unknown age and digest`() {
        val store = DesktopRuleSetStore(cache, bundledDirectory = null)
        Files.createDirectories(cache)
        Files.writeString(target, "SRSdata")
        for (meta in listOf(null, JSONObject(), JSONObject().put("sha256", ""))) {
            val files = JSONObject().put(entry.cacheFileName, meta)
            Files.writeString(cache.resolve("state.json"), JSONObject().put("files", files).toString())
            val status = store.status(config).single { it.fileName == entry.cacheFileName }
            assertEquals(RuleSetStatus.Source.CACHE, status.source)
            assertEquals(7L, status.sizeBytes)
            assertNull(status.updatedAt)
            assertNull(status.sha256)
            assertNull(store.lastUpdate())
        }
    }

    @Test
    fun `invalid magic and out of range lengths fall back to packaged rules`() {
        val bundled = Files.createDirectory(root.resolve("package"))
        val fallback = Files.writeString(bundled.resolve(entry.fileName), "SRSfallback")
        val store = DesktopRuleSetStore(cache, bundled)
        Files.createDirectories(cache)
        for (invalid in listOf("SR", "XRS", "SXS", "SRX", "SRSoversized")) {
            Files.writeString(target, invalid)
            if (invalid.startsWith("SRS")) {
                java.io.RandomAccessFile(target.toFile(), "rw").use {
                    it.setLength(DesktopRuleSetStore.MAX_BYTES + 1L)
                }
            }
            assertEquals(fallback.toString(), store.catalogPath(entry))
            val status = store.status(config).single { it.fileName == entry.cacheFileName }
            assertEquals(RuleSetStatus.Source.PACKAGE, status.source)
            assertEquals(Files.size(fallback), status.sizeBytes)
        }
    }

    @Test
    fun `catalog digest mismatch falls back until a validated refresh repairs the cache`() {
        val bundled = Files.createDirectory(root.resolve("package"))
        val fallback = Files.writeString(bundled.resolve(entry.fileName), "SRSpackaged")
        var reject = false
        val store = DesktopRuleSetStore(
            cacheDirectory = cache,
            bundledDirectory = bundled,
            fetcher = { _, _ -> "SRSdownloaded".toByteArray() },
            validatorFactory = {
                RuleSetValidator {
                    if (reject) throw IOException("invalid list")
                }
            },
        )
        assertTrue(store.update(config).failed.isEmpty())
        assertEquals(target.toString(), store.catalogPath(entry))

        Files.writeString(target, "SRStampered")
        assertEquals(fallback.toString(), store.catalogPath(entry))
        val status = store.status(config).single { it.fileName == entry.cacheFileName }
        assertEquals(RuleSetStatus.Source.PACKAGE, status.source)

        reject = true
        assertTrue(entry.cacheFileName in store.update(config).failed)
        assertEquals(fallback.toString(), store.catalogPath(entry))
        reject = false
        assertTrue(store.update(config).failed.isEmpty())
        assertEquals(target.toString(), store.catalogPath(entry))
        assertEquals("SRSdownloaded", Files.readString(target))
    }

    @Test
    fun `refresh failures without messages retain the last valid cached list`() {
        Files.createDirectories(cache)
        Files.writeString(target, "SRSoriginal")
        for (failure in listOf(IOException(), IllegalArgumentException())) {
            val store = DesktopRuleSetStore(cache, bundledDirectory = null, fetcher = { _, _ -> throw failure })
            val report = store.update(config)
            assertEquals(failure.javaClass.simpleName, report.failed[entry.cacheFileName])
            assertEquals("SRSoriginal", Files.readString(target))
            assertEquals(target.toString(), store.catalogPath(entry))
            assertNull(store.lastUpdate())
        }
    }
}

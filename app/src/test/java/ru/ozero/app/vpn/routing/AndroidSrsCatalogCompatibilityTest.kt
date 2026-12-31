package ru.ozero.app.vpn.routing

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipFile
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidSrsCatalogCompatibilityTest {

    @TempDir lateinit var tmp: File

    @Test
    fun `published v1 domain catalogs survive download and replacement on Android`() {
        val archivePath = "desktop/rulesets/vendor/region-rule-sets.zip"
        val repository = generateSequence(File("").absoluteFile) { it.parentFile }
            .first { File(it, archivePath).isFile }
        val target = File(tmp, "cached.srs")
        val cache = RuleSetValidationCache()
        ZipFile(File(repository, archivePath)).use { archive ->
            for (name in listOf("ru/geosite-telegram.srs", "ru/geosite-youtube.srs", "ru/geosite-ru-blocked.srs")) {
                val content = archive.getInputStream(archive.getEntry(name)).use { it.readBytes() }
                target.writeBytes(content)
                assertTrue(isValidRuleSet(target), name)
                assertTrue(cache.isValid(target), name)
                target.writeBytes(content.copyOf(content.size / 2))
                assertFalse(isValidRuleSet(target), name)
                assertFalse(cache.isValid(target), name)
                target.writeBytes(content)
                assertTrue(cache.isValid(target), name)
            }
        }
    }
}

package ru.ozero.app.vpn.routing

import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidRuleSetCacheLinkTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `previously validated content is rejected when cache entry becomes a symbolic link`() {
        val target = File(directory, "target.srs")
        val entry = File(directory, "entry.srs")
        val content = testRuleSetBytes()
        target.writeBytes(content)
        entry.writeBytes(content)
        val cache = RuleSetValidationCache()
        assertTrue(cache.isValid(entry))

        Files.delete(entry.toPath())
        Files.createSymbolicLink(entry.toPath(), target.toPath())
        assertFalse(isValidRuleSet(entry))
        assertFalse(cache.isValid(entry))
        assertContentEquals(content, target.readBytes())
        assertTrue(cache.isValid(target))
    }
}

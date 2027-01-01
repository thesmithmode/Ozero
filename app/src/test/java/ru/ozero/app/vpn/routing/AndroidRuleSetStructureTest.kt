package ru.ozero.app.vpn.routing

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidRuleSetStructureTest {
    @TempDir
    lateinit var directory: File

    private fun accepts(version: Int, vararg fields: Int): Boolean {
        val file = File(directory, "candidate")
        val payload = (listOf(1, 0) + fields.toList() + listOf(255, 0)).map(Int::toByte).toByteArray()
        file.writeBytes(testRuleSetBytes(version, payload))
        return isValidRuleSet(file)
    }

    private fun port(value: String): IntArray = intArrayOf(8, 1, value.length, *value.map { it.code }.toIntArray())

    @Test
    fun `port ranges accept open bounds and reject malformed or reversed values`() {
        for (range in listOf("0:65535", ":443", "1024:", ":")) {
            assertTrue(accepts(1, *port(range)), range)
        }
        for (range in listOf("", "443", "1::2", "65536:", ":65536", "9:8", "a:3")) {
            assertFalse(accepts(1, *port(range)), range)
        }
    }

    @Test
    fun `versioned fields reject older versions and repeated fields`() {
        assertTrue(accepts(3, 18, 1, 1))
        assertTrue(accepts(3, 19))
        assertTrue(accepts(3, 20))
        assertFalse(accepts(2, 18, 1, 1))
        assertFalse(accepts(2, 19))
        assertFalse(accepts(2, 20))
        assertFalse(accepts(1, 1, 1, 1, 65, 1, 1, 1, 66))
        assertTrue(accepts(4, 22, 1, 4, 127, 0, 0, 1, 8))
        assertFalse(accepts(3, 22, 1, 4, 127, 0, 0, 1, 8))
        assertFalse(accepts(4, 22, 1, 4, 127, 0, 0, 1, 33))
        assertTrue(accepts(4, 21, 1, 0, 1, 4, 127, 0, 0, 1, 8))
        assertFalse(accepts(3, 21, 1, 0, 1, 4, 127, 0, 0, 1, 8))
    }

    @Test
    fun `combined flags and inversion respect versions and field uniqueness`() {
        val file = File(directory, "combined-flags.srs")
        fun valid(version: Int, vararg payload: Int): Boolean {
            file.writeBytes(testRuleSetBytes(version, payload.map(Int::toByte).toByteArray()))
            return isValidRuleSet(file)
        }

        for (inverted in 0..1) {
            assertTrue(valid(3, 1, 0, 19, 20, 255, inverted))
            assertTrue(valid(4, 1, 1, 1, 1, 0, 19, 20, 255, inverted, inverted))
        }
        assertFalse(valid(2, 1, 0, 19, 20, 255, 0))
        assertFalse(valid(4, 1, 0, 19, 20, 20, 255, 0))
        assertFalse(valid(4, 1, 1, 1, 1, 0, 19, 20, 255, 0, 2))
    }

    @Test
    fun `address sets reject mixed families and descending ranges`() {
        val header = intArrayOf(5, 1, 0, 0, 0, 0, 0, 0, 0, 1)
        assertTrue(accepts(1, *header, 4, 1, 2, 3, 4, 4, 1, 2, 3, 5))
        assertFalse(accepts(1, *header, 4, 1, 2, 3, 5, 4, 1, 2, 3, 4))
        assertFalse(accepts(1, *header, 4, 1, 2, 3, 4, 16, *IntArray(16)))
        assertFalse(accepts(1, *header, 3, 1, 2, 3))
    }

    @Test
    fun `domain trie rejects inconsistent leaf and label counts`() {
        val word = intArrayOf(0, 0, 0, 0, 0, 0, 0, 1)
        val matcher = intArrayOf(2, 0, 1, *word, 1, *word, 0)
        assertTrue(accepts(1, *matcher))
        assertTrue(accepts(2, 16, *matcher.drop(1).toIntArray()))
        assertFalse(accepts(1, 16, *matcher.drop(1).toIntArray()))
        val badLeaf = matcher.copyOf().also { it[10] = 0 }
        assertFalse(accepts(1, *badLeaf))
        val badLabels = matcher.copyOf().also { it[it.lastIndex] = 1 }
        assertFalse(accepts(1, *badLabels))
    }
}

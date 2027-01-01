package ru.ozero.app.vpn.routing

import java.io.File
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidRuleSetListValidationTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `later malformed list entries invalidate the entire rule and cannot be cached`() {
        val file = File(directory, "lists.srs")
        val cache = RuleSetValidationCache()
        fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }
        val rangePrefix = bytes(2, 3) + "1:2".toByteArray() + bytes(3)
        val invalidRange = rangePrefix + "3:x".toByteArray() + bytes(255, 0)
        val validRange = rangePrefix + "3:4".toByteArray()
        val cases = listOf(
            listOf(0, 7, 9) to (bytes(2, 0, 80, 1) to bytes(2, 0, 80, 1, 187)),
            listOf(1, 3, 4, 11, 12, 13, 14, 15, 17) to
                (bytes(2, 1, 97, 3, 98) to bytes(2, 1, 97, 3, 98, 99, 100)),
            listOf(8, 10) to (invalidRange to validRange),
        )
        for ((items, data) in cases) {
            for (item in items) {
                val prefix = bytes(1, 0, item)
                file.writeBytes(testRuleSetBytes(4, prefix + data.first))
                assertFalse(isValidRuleSet(file), "invalid item=$item")
                assertFalse(cache.isValid(file), "invalid cache item=$item")
                file.writeBytes(testRuleSetBytes(4, prefix + data.second + bytes(255, 0)))
                assertTrue(isValidRuleSet(file), "valid item=$item")
                assertTrue(cache.isValid(file), "valid cache item=$item")
            }
        }
    }
}

package ru.ozero.app.vpn.routing

import java.io.File
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidRuleSetMixedConditionsTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `empty fields cannot mask a later invalid condition or form a rule alone`() {
        val file = File(directory, "candidate.srs")
        val cache = RuleSetValidationCache()
        fun accepts(vararg bytes: Int): Boolean {
            file.writeBytes(testRuleSetBytes(4, bytes.map(Int::toByte).toByteArray()))
            val direct = isValidRuleSet(file)
            if (direct) {
                assertTrue(cache.isValid(file))
            } else {
                assertFalse(cache.isValid(file))
            }
            return direct
        }

        assertFalse(accepts(1, 0, 0, 0, 1, 0, 18, 0, 21, 0, 22, 0, 255, 0))
        assertTrue(accepts(1, 0, 0, 0, 1, 0, 18, 0, 21, 0, 22, 0, 19, 255, 0))
        assertFalse(accepts(1, 0, 19, 0, 0, 22, 1, 4, 192, 0, 2, 1, 33, 255, 0))
        assertTrue(accepts(1, 0, 19, 0, 0, 22, 1, 4, 192, 0, 2, 1, 32, 255, 0))
    }

    @Test
    fun `port range maximum encoded length is enforced for both source and destination`() {
        val file = File(directory, "ranges.srs")
        for (field in listOf(8, 10)) {
            for (length in listOf(128, 129)) {
                val range = "0".repeat(length - 1) + ":"
                val payload = byteArrayOf(1, 0, field.toByte(), 1, (length or 128).toByte(), 1) +
                    range.toByteArray() + byteArrayOf(255.toByte(), 0)
                file.writeBytes(testRuleSetBytes(4, payload))
                if (length == 128) {
                    assertTrue(isValidRuleSet(file), "field=$field length=$length")
                } else {
                    assertFalse(isValidRuleSet(file), "field=$field length=$length")
                }
            }
        }
    }
}

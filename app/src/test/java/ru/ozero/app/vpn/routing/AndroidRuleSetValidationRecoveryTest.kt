package ru.ozero.app.vpn.routing

import java.io.File
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidRuleSetValidationRecoveryTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `string lengths spanning varint boundaries require exactly the declared bytes`() {
        val file = File(directory, "lengths.srs")
        val cache = RuleSetValidationCache()
        val lengths = listOf(
            127 to byteArrayOf(127),
            128 to byteArrayOf(-128, 1),
            16383 to byteArrayOf(-1, 127),
            16384 to byteArrayOf(-128, -128, 1),
        )
        for ((length, encoded) in lengths) {
            val prefix = byteArrayOf(1, 0, 1, 1) + encoded
            val value = ByteArray(length) { 'a'.code.toByte() }
            file.writeBytes(testRuleSetBytes(payload = prefix + value + byteArrayOf(-1, 0)))
            assertTrue(isValidRuleSet(file), "length=$length")
            assertTrue(cache.isValid(file), "cache length=$length")

            file.writeBytes(testRuleSetBytes(payload = prefix + value.copyOf(length - 1)))
            assertFalse(isValidRuleSet(file), "truncated length=$length")
            assertFalse(cache.isValid(file), "cache truncated length=$length")
        }
    }

    @Test
    fun `corrupt compressed streams are rejected and a restored file is accepted`() {
        val file = File(directory, "stream.srs")
        val cache = RuleSetValidationCache()
        val valid = testRuleSetBytes()
        val damagedChecksum = valid.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        val invalid = (1..4).map { valid.copyOf(valid.size - it) } +
            listOf(damagedChecksum, valid + valid.copyOfRange(4, valid.size))

        for ((index, bytes) in invalid.withIndex()) {
            file.writeBytes(bytes)
            assertFalse(isValidRuleSet(file), "corrupt case=$index")
            assertFalse(cache.isValid(file), "cache corrupt case=$index")
            assertFalse(cache.isValid(file), "cache repeated corrupt case=$index")
            file.writeBytes(valid)
            assertTrue(isValidRuleSet(file), "restored case=$index")
            assertTrue(cache.isValid(file), "cache restored case=$index")
        }
    }
}

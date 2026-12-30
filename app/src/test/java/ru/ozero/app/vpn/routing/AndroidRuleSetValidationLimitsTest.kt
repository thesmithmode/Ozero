package ru.ozero.app.vpn.routing

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AndroidRuleSetValidationLimitsTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `port range length limit applies to both range fields`() {
        val file = File(directory, "ports.srs")
        val cache = RuleSetValidationCache()
        for (item in listOf(8, 10)) {
            for (length in listOf(128, 129)) {
                val range = ("0".repeat(length - 1) + ":").toByteArray()
                val payload = bytes(1, 0, item, 1) + unsigned(length) + range + bytes(255, 0)
                file.writeBytes(testRuleSetBytes(payload = payload))
                if (length == 128) {
                    assertTrue(isValidRuleSet(file), "item=$item length=$length")
                    assertTrue(cache.isValid(file), "item=$item length=$length")
                } else {
                    assertFalse(isValidRuleSet(file), "item=$item length=$length")
                    assertFalse(cache.isValid(file), "item=$item length=$length")
                }
            }
        }
    }

    @Test
    fun `large string fields require every declared byte before the next field`() {
        val file = File(directory, "large.srs")
        val cache = RuleSetValidationCache()
        for (length in listOf(8192, 8193)) {
            val prefix = bytes(1, 0, 1, 1) + unsigned(length)
            val field = ByteArray(length) { 97 }
            file.writeBytes(testRuleSetBytes(payload = prefix + field + bytes(255, 0)))
            assertTrue(isValidRuleSet(file), "length=$length")
            assertTrue(cache.isValid(file), "length=$length")
            file.writeBytes(testRuleSetBytes(payload = prefix + field.copyOf(length - 1)))
            assertFalse(isValidRuleSet(file), "truncated length=$length")
            assertFalse(cache.isValid(file), "truncated length=$length")
        }
    }

    @Test
    fun `oversized counts are rejected before attempting to read their contents`() {
        val cases = listOf(
            bytes(1, 1, 0) + unsigned(5_000_001),
            bytes(1, 0, 5, 1, 0, 0, 0, 0, 0, 76, 75, 65),
            bytes(1, 0, 5, 1, 1, 0, 0, 0, 0),
        )
        val readerClass = Class.forName("ru.ozero.app.vpn.routing.SrsReader")
        val constructor = readerClass.getDeclaredConstructor(
            java.io.InputStream::class.java,
            Int::class.javaPrimitiveType,
        ).also { it.isAccessible = true }
        val readRules = readerClass.getDeclaredMethod("readRules").also { it.isAccessible = true }
        for ((index, payload) in cases.withIndex()) {
            val input = object : ByteArrayInputStream(payload) {
                override fun read(): Int {
                    val value = super.read()
                    check(value >= 0) { "read past oversized count, case=$index" }
                    return value
                }
            }
            val reader = constructor.newInstance(input, 1)
            val failure = assertFailsWith<InvocationTargetException>("case=$index") { readRules.invoke(reader) }
            assertIs<IOException>(failure.cause, "case=$index")
        }
    }

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    private fun unsigned(value: Int): ByteArray {
        var remaining = value
        val result = mutableListOf<Byte>()
        do {
            var next = remaining and 127
            remaining = remaining ushr 7
            if (remaining != 0) next = next or 128
            result.add(next.toByte())
        } while (remaining != 0)
        return result.toByteArray()
    }
}

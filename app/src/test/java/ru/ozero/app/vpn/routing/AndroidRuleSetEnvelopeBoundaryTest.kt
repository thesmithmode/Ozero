package ru.ozero.app.vpn.routing

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidRuleSetEnvelopeBoundaryTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `rejects a second compressed stream after a valid rule set`() {
        val file = File(directory, "concatenated.srs")
        val valid = testRuleSetBytes()
        val cache = RuleSetValidationCache()
        file.writeBytes(valid)
        assertTrue(isValidRuleSet(file))
        assertTrue(cache.isValid(file))
        file.writeBytes(valid + valid.copyOfRange(4, valid.size))
        assertFalse(isValidRuleSet(file))
        assertFalse(cache.isValid(file))
        assertFalse(cache.isValid(file))
    }

    @Test
    fun `rejects trailing data beyond the inflater input buffer`() {
        val file = File(directory, "boundary.srs")
        val cache = RuleSetValidationCache()
        val envelope = (8100..8200).asSequence()
            .map(::uncompressedEnvelope)
            .first { it.size == 8196 }
        assertEquals(8192 + 4, envelope.size)
        file.writeBytes(envelope)
        assertTrue(isValidRuleSet(file))
        assertTrue(cache.isValid(file))

        file.writeBytes(envelope + byteArrayOf(0))
        assertFalse(isValidRuleSet(file))
        assertFalse(cache.isValid(file))
    }

    @Test
    fun `accepts extended small varints and rejects unterminated or overflowing values`() {
        val file = File(directory, "varints.srs")
        val cache = RuleSetValidationCache()
        val extendedOne = byteArrayOf(0x81.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0)
        val rule = testDefaultRuleBytes()
        val valid = testRuleSetBytes(payload = extendedOne + rule)
        file.writeBytes(valid)
        assertTrue(isValidRuleSet(file))
        assertTrue(cache.isValid(file))

        val invalidCounts = listOf(
            ByteArray(5) { 0x80.toByte() } + byteArrayOf(0),
            ByteArray(4) { 0x80.toByte() } + byteArrayOf(2),
        )
        for (count in invalidCounts) {
            file.writeBytes(testRuleSetBytes(payload = count + rule))
            assertFalse(isValidRuleSet(file))
            assertFalse(cache.isValid(file))
        }
    }

    @Test
    fun `cache rejects a file that grows after the size check`() {
        val file = File(directory, "growing.srs")
        val original = testRuleSetBytes()
        file.writeBytes(original)
        val cache = RuleSetValidationCache()
        assertTrue(cache.isValid(file))

        val growing = object : File(file.path) {
            override fun length(): Long {
                val observed = file.length()
                RandomAccessFile(file, "rw").use { it.setLength(AndroidRuleSetStore.MAX_RULE_SET_BYTES.toLong() + 1) }
                return observed
            }
        }
        assertFalse(cache.isValid(growing))
        file.writeBytes(original)
        assertTrue(cache.isValid(file))
    }

    private fun uncompressedEnvelope(length: Int): ByteArray {
        val size = byteArrayOf(((length and 127) or 128).toByte(), (length ushr 7).toByte())
        val payload = byteArrayOf(1, 0, 1, 1) + size + ByteArray(length) { 97 } + byteArrayOf(255.toByte(), 0)
        val output = ByteArrayOutputStream()
        output.write(byteArrayOf('S'.code.toByte(), 'R'.code.toByte(), 'S'.code.toByte(), 1))
        val deflater = Deflater(Deflater.NO_COMPRESSION)
        try {
            DeflaterOutputStream(output, deflater).use { it.write(payload) }
        } finally {
            deflater.end()
        }
        return output.toByteArray()
    }
}

package ru.ozero.app.vpn.routing

import java.io.File
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AndroidRuleSetBudgetTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `a valid stream that grows past the file budget is rejected until replaced`() {
        val file = File(directory, "growing.srs")
        val small = testRuleSetBytes()
        file.writeBytes(small)
        val growing = object : File(file.path) {
            override fun length(): Long {
                val observed = file.length()
                writeStringRule(file, AndroidRuleSetStore.MAX_RULE_SET_BYTES, Deflater.NO_COMPRESSION)
                assertTrue(file.length() > AndroidRuleSetStore.MAX_RULE_SET_BYTES)
                return observed
            }
        }

        assertFalse(isValidRuleSet(growing))
        file.writeBytes(small)
        assertTrue(isValidRuleSet(file))
    }

    @Test
    fun `the decoded budget includes the final inversion flag`() {
        val file = File(directory, "decoded.srs")
        val cache = RuleSetValidationCache()
        // Four prefix bytes, four bytes of length and two closing bytes.
        val fitting = 256 * 1024 * 1024 - 10
        writeStringRule(file, fitting + 1)
        assertFalse(cache.isValid(file))
        writeStringRule(file, fitting)
        assertTrue(cache.isValid(file))
    }

    @Test
    fun `logical rule and children share one rule count budget`() {
        val file = File(directory, "nested.srs")
        val cache = RuleSetValidationCache()
        writeLogicalRule(file, children = 5_000_000)
        assertFalse(cache.isValid(file))
        writeLogicalRule(file, children = 4_999_999)
        assertTrue(cache.isValid(file))
    }

    private fun writeLogicalRule(file: File, children: Int) = envelope(file) { output ->
        output.write(byteArrayOf(1, 1, 0))
        output.writeCount(children)
        val child = byteArrayOf(0, 19, -1, 0)
        val block = ByteArray(4096) { child[it % child.size] }
        output.writeBlocks(block, children * child.size)
        output.write(0)
    }

    private fun writeStringRule(file: File, length: Int, level: Int = Deflater.BEST_SPEED) =
        envelope(file, level) { output ->
            output.write(byteArrayOf(1, 0, 3, 1))
            output.writeCount(length)
            output.writeBlocks(ByteArray(8192) { 97 }, length)
            output.write(byteArrayOf(-1, 0))
        }

    private fun OutputStream.writeBlocks(block: ByteArray, length: Int) {
        repeat(length / block.size) { write(block) }
        write(block, 0, length % block.size)
    }

    private fun OutputStream.writeCount(count: Int) {
        var remaining = count
        while (remaining >= 128) {
            write((remaining and 127) or 128)
            remaining = remaining ushr 7
        }
        write(remaining)
    }

    private fun envelope(file: File, level: Int = Deflater.BEST_SPEED, body: (OutputStream) -> Unit) {
        file.outputStream().buffered().use { raw ->
            raw.write(byteArrayOf(83, 82, 83, 4))
            val deflater = Deflater(level)
            try {
                DeflaterOutputStream(raw, deflater).use(body)
            } finally {
                deflater.end()
            }
        }
    }
}

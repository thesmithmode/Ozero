package ru.ozero.app.vpn.routing

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

// SRS encoding follows sing-box v1.13.12 common/srs and sing/common/domain.
// Validate the full structure before replacing a cached policy. The engine also
// checks rule semantics when loading the set.
internal fun isValidRuleSet(file: File): Boolean {
    return try {
        if (!isUnlinkedFile(file) || file.length() !in 8L..AndroidRuleSetStore.MAX_RULE_SET_BYTES.toLong()) {
            false
        } else {
            BoundedRuleSetInputStream(file.inputStream()).buffered().use(::validEnvelope)
        }
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

// Cache only fully validated content. File metadata is never a trust signal.
internal class RuleSetValidationCache {
    private val validated = LinkedHashSet<String>()

    fun isValid(file: File): Boolean = try {
        isEligible(file) && file.inputStream().use(::validateContents)
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun isEligible(file: File): Boolean =
        isUnlinkedFile(file) && file.length() in 8L..AndroidRuleSetStore.MAX_RULE_SET_BYTES.toLong()

    private fun validateContents(input: FileInputStream): Boolean {
        val expected = digest(BoundedRuleSetInputStream(input))
        val key = expected.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        if (contains(key)) return true
        input.channel.position(0)
        val hash = MessageDigest.getInstance("SHA-256")
        val stream = DigestInputStream(BoundedRuleSetInputStream(input), hash).buffered()
        val valid = validEnvelope(stream) && MessageDigest.isEqual(expected, hash.digest())
        if (valid) remember(key)
        return valid
    }

    @Synchronized
    private fun contains(key: String): Boolean = key in validated

    @Synchronized
    private fun remember(key: String) {
        if (validated.size >= 64) validated.remove(validated.first())
        validated.add(key)
    }
}

private fun digest(input: InputStream): ByteArray {
    val hash = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) return hash.digest()
        hash.update(buffer, 0, count)
    }
}

private class BoundedRuleSetInputStream(input: InputStream) : FilterInputStream(input) {
    private var consumed = 0L

    override fun read(): Int {
        val value = `in`.read()
        if (value >= 0) account(1)
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = `in`.read(buffer, offset, length)
        if (count > 0) account(count)
        return count
    }

    private fun account(count: Int) {
        consumed += count
        requireValid(consumed <= AndroidRuleSetStore.MAX_RULE_SET_BYTES)
    }
}

// java.nio.file is unavailable on Android 24 and 25. Compare against the
// canonical parent so a link in the cache entry itself cannot be accepted.
internal fun isUnlinkedFile(file: File): Boolean =
    file.isFile && isUnlinkedEntry(file)

internal fun isUnlinkedEntry(file: File): Boolean = try {
    val absolute = file.absoluteFile
    val parent = absolute.parentFile
    parent != null && absolute.canonicalFile == File(parent.canonicalFile, absolute.name)
} catch (_: IOException) {
    false
} catch (_: SecurityException) {
    false
}

private fun validEnvelope(input: InputStream): Boolean {
    if (input.read() != 'S'.code || input.read() != 'R'.code || input.read() != 'S'.code) return false
    val version = input.read()
    if (version !in 1..4) return false
    val inflater = Inflater()
    return try {
        val decoded = InflaterInputStream(input, inflater, 8192)
        val reader = SrsReader(BufferedInputStream(decoded), version)
        reader.readRules()
        reader.atEnd() && inflater.finished() && inflater.remaining == 0 && input.read() == -1
    } finally {
        inflater.end()
    }
}

private class SrsReader(private val input: InputStream, private val version: Int) {
    private var consumed = 0L
    private var rules = 0
    private val scratch = ByteArray(8192)

    fun readRules() {
        val count = count()
        requireValid(count > 0)
        repeat(count) { rule(0) }
    }

    fun atEnd(): Boolean = input.read() == -1

    private fun rule(depth: Int) {
        requireValid(depth <= MAX_DEPTH && ++rules <= MAX_RULE_COUNT)
        when (byte()) {
            0 -> defaultRule()
            1 -> {
                requireValid(byte() in 0..1)
                val count = count()
                requireValid(count > 0)
                repeat(count) { rule(depth + 1) }
                boolean()
            }
            else -> invalid()
        }
    }

    private fun defaultRule() {
        var hasCondition = false
        var seen = 0
        while (true) {
            val item = byte()
            if (item in 0..22) {
                val mask = 1 shl item
                // The writer emits each field once. Repeated fields overwrite
                // earlier values when read by sing-box.
                requireValid(seen and mask == 0)
                seen = seen or mask
            }
            if (item == 255) {
                boolean()
                // sing-box rejects an empty rule even when inverted.
                requireValid(hasCondition)
                return
            }
            val present = readItem(item)
            hasCondition = hasCondition || present
        }
    }

    private fun readItem(item: Int): Boolean = when (item) {
        0, 7, 9 -> count().also { skip(it.toLong() * 2) } > 0
        1, 3, 4, 8, 10, 11, 12, 13, 14, 15, 17 -> readList(item)
        2 -> {
            matcher(legacyDomain = version == 1)
            true
        }
        5, 6 -> {
            ipSet()
            true
        }
        16 -> {
            requireValid(version >= 2)
            matcher()
            true
        }
        18 -> {
            requireValid(version >= 3)
            count().also { skip(it.toLong()) } > 0
        }
        19, 20 -> {
            requireValid(version >= 3)
            true
        }
        21 -> {
            requireValid(version >= 4)
            val size = count()
            repeat(size) {
                byte() // Interface type.
                prefixes()
            }
            size > 0
        }
        22 -> {
            requireValid(version >= 4)
            prefixes() > 0
        }
        else -> invalid()
    }

    private fun readList(item: Int): Boolean {
        val size = count()
        repeat(size) {
            if (item == 8 || item == 10) portRange() else skip(unsigned().toLong())
        }
        return size > 0
    }

    private fun prefixes(): Int {
        val size = count()
        repeat(size) {
            val address = address()
            requireValid(byte() <= address.size * 8)
        }
        return size
    }

    // sing-box parses port ranges as two optional decimal uint16 values
    // separated by a colon. Reject malformed or reversed ranges before publish.
    private fun portRange() {
        val length = unsigned()
        requireValid(length in 1..128)
        var colon = false
        var first = 0
        var second = 0
        var hasEnd = false
        repeat(length) {
            val char = byte()
            if (char == ':'.code) {
                requireValid(!colon)
                colon = true
            } else {
                requireValid(char in '0'.code..'9'.code)
                val digit = char - '0'.code
                if (colon) {
                    second = second * 10 + digit
                    requireValid(second <= 65535)
                    hasEnd = true
                } else {
                    first = first * 10 + digit
                    requireValid(first <= 65535)
                }
            }
        }
        requireValid(colon && first <= (if (hasEnd) second else 65535))
    }

    private fun ipSet() {
        requireValid(byte() == 1)
        var size = 0L
        repeat(8) {
            val next = byte()
            requireValid(size <= MAX_RULE_COUNT.toLong())
            size = (size shl 8) or next.toLong()
        }
        requireValid(size <= MAX_RULE_COUNT)
        repeat(size.toInt()) {
            val from = address()
            val to = address()
            requireValid(from.size == to.size)
            var comparison = 0
            for (index in from.indices) {
                if (comparison == 0) comparison = (from[index].toInt() and 255) - (to[index].toInt() and 255)
            }
            requireValid(comparison <= 0)
        }
    }

    private fun address(): ByteArray {
        val length = unsigned()
        requireValid(length == 4 || length == 16)
        return ByteArray(length) { byte().toByte() }
    }

    private fun matcher(legacyDomain: Boolean = false) {
        // sing v0.8.10 reads and discards this reserved byte. The catalog's v1 domain sets use 1.
        val marker = byte()
        requireValid(marker == 0 || (legacyDomain && marker == 1))
        val leavesWords = unsigned()
        requireValid(leavesWords <= (MAX_TRIE_NODES + 63) / 64)
        var lastLeaf = -1
        repeat(leavesWords) { index ->
            val word = word()
            if (word != 0L) lastLeaf = index * 64 + 63 - java.lang.Long.numberOfLeadingZeros(word)
        }
        val words = unsigned()
        requireValid(words in 1..((2 * MAX_TRIE_NODES + 63) / 64))
        val trie = TrieState()
        repeat(words) { index ->
            readTrieWord(word(), index == words - 1, trie)
        }
        requireValid(trie.pending == 0 && trie.nodes == trie.labels + 1 && lastLeaf == trie.nodes - 1)
        val labelBytes = unsigned()
        requireValid(labelBytes == trie.labels)
        skip(labelBytes.toLong())
    }

    private fun readTrieWord(word: Long, lastWord: Boolean, trie: TrieState) {
        requireValid(trie.pending > 0)
        for (bit in 0 until 64) {
            if (trie.pending == 0) {
                requireValid(word ushr bit == 0L && lastWord)
                return
            }
            if ((word ushr bit) and 1L != 0L) {
                trie.nodes++
                trie.pending--
            } else {
                trie.labels++
                trie.pending++
                requireValid(trie.labels < MAX_TRIE_NODES)
            }
        }
    }

    private fun word(): Long {
        var value = 0L
        repeat(8) { value = (value shl 8) or byte().toLong() }
        return value
    }

    private fun boolean() = requireValid(byte() in 0..1)

    private fun count(): Int = unsigned().also { requireValid(it <= MAX_RULE_COUNT) }

    private fun unsigned(): Int {
        var value = 0L
        for (shift in 0..28 step 7) {
            val next = byte()
            value = value or ((next and 127).toLong() shl shift)
            requireValid(value <= MAX_DECODED_BYTES)
            if (next and 128 == 0) return value.toInt()
        }
        invalid()
    }

    private fun byte(): Int {
        requireValid(consumed < MAX_DECODED_BYTES)
        val value = input.read()
        if (value < 0) throw EOFException()
        consumed++
        return value
    }

    private fun skip(size: Long) {
        requireValid(size <= MAX_DECODED_BYTES - consumed)
        var remaining = size
        while (remaining > 0) {
            val read = input.read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
            if (read < 0) throw EOFException()
            consumed += read
            remaining -= read
        }
    }
}

private class TrieState(var pending: Int = 1, var nodes: Int = 0, var labels: Int = 0)

private fun requireValid(condition: Boolean) {
    if (!condition) invalid()
}

private fun invalid(): Nothing = throw IOException("Invalid rule-set")

private const val MAX_RULE_COUNT = 5_000_000
private const val MAX_TRIE_NODES = 32_000_000
private const val MAX_DEPTH = 64
private const val MAX_DECODED_BYTES = 256L * 1024 * 1024

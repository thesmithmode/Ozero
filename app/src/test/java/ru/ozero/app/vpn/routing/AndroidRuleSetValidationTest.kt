package ru.ozero.app.vpn.routing

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.Base64
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidRuleSetValidationTest {
    @TempDir
    lateinit var directory: File

    private val file get() = File(directory, "candidate.srs")

    @Test
    fun `accepts pinned upstream binary rule sets and rejects truncated copies`() {
        for (encoded in upstreamVectors) {
            val bytes = Base64.getDecoder().decode(encoded)
            file.writeBytes(bytes)
            assertTrue(isValidRuleSet(file))
            file.writeBytes(bytes.copyOf(bytes.size - 1))
            assertFalse(isValidRuleSet(file))
        }
    }

    @Test
    fun `validation cache follows content across replacements and rejects same metadata corruption`() {
        val cache = RuleSetValidationCache()
        val original = testRuleSetBytes()
        file.writeBytes(original)
        val modified = file.lastModified()
        assertTrue(cache.isValid(file))
        assertTrue(cache.isValid(file))

        val corrupted = original.copyOf()
        corrupted[corrupted.lastIndex] = (corrupted.last().toInt() xor 1).toByte()
        file.writeBytes(corrupted)
        assertTrue(file.setLastModified(modified))
        assertFalse(cache.isValid(file))
        assertFalse(cache.isValid(file))

        file.writeBytes(original)
        assertTrue(cache.isValid(file))
        val other = File(directory, "same-content.srs")
        other.writeBytes(original)
        assertTrue(cache.isValid(other))
        file.delete()
        assertFalse(cache.isValid(file))
        Files.createSymbolicLink(file.toPath(), other.toPath())
        assertFalse(cache.isValid(file))
    }

    @Test
    fun `accepts every supported item encoding at its minimum version`() {
        val stringList = octets(2, 1, 97, 2, 98, 99)
        val rangeList = octets(2, 3, 49, 58, 50, 1, 58)
        val numbers = octets(2, 0, 1, 255, 255)
        val ipSet = octets(1, 0, 0, 0, 0, 0, 0, 0, 1, 4, 1, 2, 3, 4, 4, 1, 2, 3, 5)
        val matcher = matcher(listOf(2L), listOf(6L), octets(97))
        val cases = listOf(
            Triple(0, 1, numbers), Triple(1, 1, stringList), Triple(2, 1, matcher),
            Triple(3, 1, stringList), Triple(4, 1, stringList), Triple(5, 1, ipSet),
            Triple(6, 1, ipSet), Triple(7, 1, numbers), Triple(8, 1, rangeList),
            Triple(9, 1, numbers), Triple(10, 1, rangeList), Triple(11, 1, stringList),
            Triple(12, 1, stringList), Triple(13, 1, stringList), Triple(14, 1, stringList),
            Triple(15, 1, stringList), Triple(16, 2, matcher), Triple(17, 1, stringList),
            Triple(18, 3, octets(2, 0, 1)), Triple(19, 3, octets()), Triple(20, 3, octets()),
            Triple(21, 4, octets(1, 0, 1, 4, 127, 0, 0, 0, 8)),
            Triple(22, 4, octets(1, 16) + ByteArray(16) + octets(64)),
        )
        for ((item, version, data) in cases) {
            val payload = itemPayload(item, data)
            for (supported in version..4) {
                file.writeBytes(testRuleSetBytes(supported, payload))
                assertTrue(isValidRuleSet(file), "item=$item version=$supported")
            }
            if (version > 1) {
                file.writeBytes(testRuleSetBytes(version - 1, payload))
                assertFalse(isValidRuleSet(file), "item=$item version=${version - 1}")
            }
        }
    }

    @Test
    fun `legacy matcher marker is accepted only for version one domain fields`() {
        val legacyMatcher = matcher(listOf(2L), listOf(6L), octets(97)).also { it[0] = 1 }
        val cache = RuleSetValidationCache()
        for ((version, item, accepted) in listOf(
            Triple(1, 2, true),
            Triple(2, 2, false),
            Triple(4, 2, false),
            Triple(2, 16, false),
        )) {
            file.writeBytes(testRuleSetBytes(version, itemPayload(item, legacyMatcher)))
            assertTrue(isValidRuleSet(file) == accepted, "version=$version item=$item")
            assertTrue(cache.isValid(file) == accepted, "cache version=$version item=$item")
        }
    }

    @Test
    fun `legacy domain matcher rejects unknown marker without caching it`() {
        val cache = RuleSetValidationCache()
        for ((marker, accepted) in listOf(0 to true, 1 to true, 2 to false)) {
            val domain = matcher(listOf(2L), listOf(6L), octets(97)).also { it[0] = marker.toByte() }
            file.writeBytes(testRuleSetBytes(1, itemPayload(2, domain)))
            if (accepted) {
                assertTrue(isValidRuleSet(file), "marker=$marker")
                assertTrue(cache.isValid(file), "marker=$marker")
            } else {
                assertFalse(isValidRuleSet(file), "marker=$marker")
                assertFalse(cache.isValid(file), "marker=$marker")
                assertFalse(cache.isValid(file), "repeated marker=$marker")
            }
        }
    }

    @Test
    fun `validates nested rules and all records including truncated suffixes`() {
        val defaultRule = testDefaultRuleBytes()
        val payload = octets(2) + defaultRule + octets(1, 1, 2) + defaultRule +
            octets(1, 0, 1) + defaultRule + octets(0, 1)
        file.writeBytes(testRuleSetBytes(4, payload))
        assertTrue(isValidRuleSet(file))
        for (size in payload.indices) {
            file.writeBytes(testRuleSetBytes(4, payload.copyOf(size)))
            assertFalse(isValidRuleSet(file), "truncated at $size")
        }
        file.writeBytes(testRuleSetBytes(4, payload + octets(0)))
        assertFalse(isValidRuleSet(file), "extra decoded byte")

        val tooDeep = ByteArray(65 * 3) { index -> octets(1, 0, 1)[index % 3] } +
            octets(0, 255, 0) + ByteArray(65)
        file.writeBytes(testRuleSetBytes(4, octets(1) + tooDeep))
        assertFalse(isValidRuleSet(file), "excessive nesting")
    }

    @Test
    fun `nesting accepts depth limit and rejects one additional level`() {
        fun nested(depth: Int, mode: Int, inverted: Int): ByteArray =
            octets(1) + ByteArray(depth * 3) { index -> octets(1, mode, 1)[index % 3] } +
                testDefaultRuleBytes() + ByteArray(depth) { inverted.toByte() }

        for (mode in 0..1) {
            for (inverted in 0..1) {
                val cache = RuleSetValidationCache()
                for (depth in listOf(64, 65)) {
                    file.writeBytes(testRuleSetBytes(4, nested(depth, mode, inverted)))
                    val expected = depth == 64
                    assertTrue(isValidRuleSet(file) == expected, "depth=$depth mode=$mode inverted=$inverted")
                    assertTrue(cache.isValid(file) == expected, "cache depth=$depth mode=$mode inverted=$inverted")
                }
            }
        }
    }

    @Test
    fun `rejects malformed item lengths modes addresses and flags`() {
        val invalid = listOf(
            octets(1, 2), // Unknown rule type.
            itemPayload(8, octets(1, 3, 47, 58, 49)), // Non-digit below ASCII zero.
            itemPayload(1, octets(1, 128, 128, 128, 128, 1)), // Length exceeds the remaining decode budget.
            itemPayload(1, octets(1, 129, 128, 128, 128, 1)), // Length exceeds the absolute decode budget.
            octets(1, 1, 2, 1, 0, 255, 0, 0), // Invalid logical mode.
            octets(1, 1, 0, 0, 0), // Empty logical rule.
            octets(1, 0, 255, 2), // Invalid invert flag.
            octets(1, 0, 255, 0), // Empty default rule.
            octets(1, 0, 255, 1), // Inversion does not make an empty rule valid.
            itemPayload(1, octets(0)), // Empty string list.
            itemPayload(0, octets(0)), // Empty port list.
            itemPayload(18, octets(0)), // Empty byte list.
            itemPayload(21, octets(0)), // Empty interface map.
            itemPayload(22, octets(0)), // Empty prefix list.
            octets(1, 0, 1, 1, 1, 97, 1, 0, 255, 0), // Repeated field overrides a condition.
            itemPayload(8, octets(1, 0)),
            itemPayload(8, octets(1, 1, 49)), // Missing colon.
            itemPayload(10, octets(1, 2, 58, 58)),
            itemPayload(10, octets(1, 3, 50, 58, 49)), // Reversed range.
            itemPayload(10, octets(1, 7, 54, 53, 53, 51, 54, 58, 49)), // Overflow.
            itemPayload(8, octets(1, 3, 49, 58, 120)),
            octets(1, 0, 23, 255, 0), // Unknown item.
            itemPayload(0, octets(2, 0, 1)), // Truncated uint16 list.
            itemPayload(1, octets(1, 127, 97)), // Truncated string.
            itemPayload(1, octets(128, 128, 128, 128, 128, 0)),
            itemPayload(1, octets(255, 255, 255, 127)),
            itemPayload(5, octets(2)), // Unknown IP set version.
            itemPayload(5, octets(1, 1, 0, 0, 0, 0, 0, 0, 0)),
            itemPayload(6, octets(1, 0, 0, 0, 0, 0, 0, 0, 1, 3, 1, 2, 3)),
            itemPayload(6, octets(1, 0, 0, 0, 0, 0, 0, 0, 1, 4, 1, 2, 3, 5, 4, 1, 2, 3, 4)),
            itemPayload(6, octets(1, 0, 0, 0, 0, 0, 0, 0, 1, 4, 1, 2, 3, 4, 16) + ByteArray(16)),
            itemPayload(22, octets(1, 4, 127, 0, 0, 0, 33)),
            itemPayload(21, octets(1, 0, 1, 16) + ByteArray(16) + octets(129)),
        )
        for ((index, payload) in invalid.withIndex()) {
            file.writeBytes(testRuleSetBytes(4, payload))
            assertFalse(isValidRuleSet(file), "case=$index")
        }
    }

    @Test
    fun `checks succinct matcher topology and word boundaries`() {
        val bits = LongArray(2)
        for (index in 0..80) {
            if (index % 2 == 1 || index == 80) {
                bits[index / 64] = bits[index / 64] or (1L shl (index % 64))
            }
        }
        val chain = matcher(listOf(1L shl 40), bits.toList(), ByteArray(40) { 97 })
        file.writeBytes(testRuleSetBytes(2, itemPayload(2, chain)))
        assertTrue(isValidRuleSet(file))
        val invalid = listOf(
            octets(1) + matcher(listOf(2L), listOf(6L), octets(97)), // Matcher version.
            matcher(emptyList(), listOf(6L), octets(97)), // Missing terminal leaf.
            matcher(listOf(4L), listOf(6L), octets(97)), // Leaf outside trie.
            matcher(listOf(2L), emptyList(), octets(97)),
            matcher(listOf(2L), listOf(0L), octets(97)), // Unterminated tree.
            matcher(listOf(2L), listOf(6L or (1L shl 8)), octets(97)), // Nonzero padding.
            matcher(listOf(2L), listOf(6L, 0L), octets(97)), // Redundant word.
            matcher(listOf(2L), listOf(6L), octets()), // Label count mismatch.
            matcher(listOf(1L), listOf(1L), octets(97)), // Extra label.
        )
        for ((index, data) in invalid.withIndex()) {
            file.writeBytes(testRuleSetBytes(2, itemPayload(2, data)))
            assertFalse(isValidRuleSet(file), "case=$index")
        }
    }

    @Test
    fun `matcher verifies leaf positions across multiple bitmap words`() {
        val bits = LongArray(3)
        for (index in 0..130) {
            if (index % 2 == 1 || index == 130) {
                bits[index / 64] = bits[index / 64] or (1L shl (index % 64))
            }
        }
        val labels = ByteArray(65) { 97 }
        val cases = listOf(
            Triple(listOf(0L, 2L), bits.toList(), true),
            Triple(listOf(0L, 1L), bits.toList(), false),
            Triple(listOf(0L, 4L), bits.toList(), false),
            Triple(listOf(0L, 2L), bits.dropLast(1), false),
            Triple(listOf(0L, 2L), bits.toList() + 0L, false),
        )
        for ((leaves, bitmap, accepted) in cases) {
            val payload = itemPayload(2, matcher(leaves, bitmap, labels))
            file.writeBytes(testRuleSetBytes(2, payload))
            assertTrue(isValidRuleSet(file) == accepted, "leaves=$leaves bitmap=$bitmap")
            assertTrue(RuleSetValidationCache().isValid(file) == accepted, "leaves=$leaves bitmap=$bitmap")
        }
    }

    @Test
    fun `rejects directories oversized files and symbolic links`() {
        assertFalse(isValidRuleSet(directory))
        RandomAccessFile(file, "rw").use { it.setLength(AndroidRuleSetStore.MAX_RULE_SET_BYTES.toLong() + 1) }
        assertFalse(isValidRuleSet(file))
        file.delete()
        val target = File(directory, "target.srs")
        target.writeBytes(testRuleSetBytes())
        Files.createSymbolicLink(file.toPath(), target.toPath())
        assertFalse(isValidRuleSet(file))
    }

    @Test
    fun `cache evicts old entries without changing validation results`() {
        val cache = RuleSetValidationCache()
        for (value in 0..64) {
            file.writeBytes(testRuleSetBytes(payload = itemPayload(1, octets(1, 1, value))))
            assertTrue(cache.isValid(file), "value=$value")
        }
        file.writeBytes(testRuleSetBytes(payload = itemPayload(1, octets(1, 1, 0))))
        assertTrue(cache.isValid(file))
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertFalse(cache.isValid(file))
        RandomAccessFile(file, "rw").use { it.setLength(AndroidRuleSetStore.MAX_RULE_SET_BYTES.toLong() + 1) }
        assertFalse(cache.isValid(file))
    }

    @Test
    fun `rejects malformed headers and checks mixed empty and nonempty fields`() {
        val valid = testRuleSetBytes()
        for (offset in 0..2) {
            val damaged = valid.copyOf().also { it[offset] = 0 }
            file.writeBytes(damaged)
            assertFalse(isValidRuleSet(file), "magic offset=$offset")
        }
        val mixed = octets(1, 0, 1, 0, 3, 1, 1, 97, 255, 0)
        file.writeBytes(testRuleSetBytes(payload = mixed))
        assertTrue(isValidRuleSet(file))
        val nestedBadInvert = octets(1, 1, 0, 1) + testDefaultRuleBytes() + octets(2)
        file.writeBytes(testRuleSetBytes(payload = nestedBadInvert))
        assertFalse(isValidRuleSet(file))
    }

    @Test
    fun `both validators reject unsupported envelopes and accept multiple populated conditions`() {
        val valid = testRuleSetBytes()
        val cache = RuleSetValidationCache()
        for (version in listOf(0, 5, 255)) {
            file.writeBytes(valid.copyOf().also { it[3] = version.toByte() })
            assertFalse(isValidRuleSet(file), "version=$version")
            assertFalse(cache.isValid(file), "version=$version")
        }
        file.writeBytes(valid + octets(1))
        assertFalse(isValidRuleSet(file), "trailing compressed data")
        assertFalse(cache.isValid(file), "trailing compressed data")

        val multipleFields = octets(1, 0, 1, 1, 1, 97, 3, 1, 1, 98, 255, 0)
        file.writeBytes(testRuleSetBytes(payload = multipleFields))
        assertTrue(isValidRuleSet(file))
        assertTrue(cache.isValid(file))
    }

    @Test
    fun `checks range overflow and oversized encoded counts`() {
        val invalid = listOf(
            itemPayload(8, octets(1, 6, 58, 54, 53, 53, 51, 54)),
            itemPayload(8, octets(1, 129, 1)),
            itemPayload(5, octets(1, 0, 0, 0, 0, 0, 76, 75, 65)),
            itemPayload(2, octets(0, 161, 194, 30)),
            itemPayload(2, octets(0, 0, 193, 132, 61)),
        )
        for ((index, payload) in invalid.withIndex()) {
            file.writeBytes(testRuleSetBytes(4, payload))
            assertFalse(isValidRuleSet(file), "case=$index")
        }
        for (range in listOf(":", "65535:", ":65535", "0:0")) {
            val bytes = range.toByteArray()
            file.writeBytes(testRuleSetBytes(payload = itemPayload(8, octets(1, bytes.size) + bytes)))
            assertTrue(isValidRuleSet(file), "range=$range")
        }
    }

    @Test
    fun `filesystem failures reject validation without propagating`() {
        val denied = object : File(directory, "denied") {
            override fun isFile(): Boolean = throw SecurityException("denied")
        }
        assertFalse(isValidRuleSet(denied))
        assertFalse(RuleSetValidationCache().isValid(denied))

        for (failure in listOf(IOException("unavailable"), SecurityException("denied"))) {
            val unresolved = object : File(directory, "unresolved") {
                override fun getAbsoluteFile(): File = throw failure
            }
            assertFalse(isUnlinkedEntry(unresolved))
        }
    }

    @Test
    fun `validation rejects a file that disappears or becomes inaccessible after metadata checks`() {
        val missing = File(directory, "removed.srs")
        var denyLength = false
        val candidate = object : File(missing.path) {
            override fun isFile(): Boolean = true
            override fun getAbsoluteFile(): File = missing.absoluteFile
            override fun length(): Long {
                if (denyLength) throw SecurityException("access revoked")
                return 16L
            }
        }
        assertFalse(isValidRuleSet(candidate))
        assertFalse(RuleSetValidationCache().isValid(candidate))

        denyLength = true
        assertFalse(isValidRuleSet(candidate))
        assertFalse(RuleSetValidationCache().isValid(candidate))
    }

    @Test
    fun `IPv6 address ranges compare every unsigned byte and reject reversed bounds`() {
        val start = ByteArray(16).also {
            it[14] = 0x7f
            it[15] = 0xff.toByte()
        }
        val end = ByteArray(16).also { it[14] = 0x80.toByte() }
        fun range(from: ByteArray, to: ByteArray): ByteArray =
            itemPayload(5, octets(1, 0, 0, 0, 0, 0, 0, 0, 1, 16) + from + octets(16) + to)

        for ((from, to, accepted) in listOf(Triple(start, end, true), Triple(end, start, false))) {
            file.writeBytes(testRuleSetBytes(4, range(from, to)))
            if (accepted) assertTrue(isValidRuleSet(file)) else assertFalse(isValidRuleSet(file))
        }
    }

    @Test
    fun `prefix and address boundaries are validated for both address families`() {
        val valid = listOf(
            itemPayload(22, octets(1, 4, 192, 0, 2, 1, 0)),
            itemPayload(22, octets(1, 4, 192, 0, 2, 1, 32)),
            itemPayload(22, octets(1, 16) + ByteArray(16) + octets(128)),
            itemPayload(5, octets(1, 0, 0, 0, 0, 0, 0, 0, 1, 4, 1, 2, 3, 4, 4, 1, 2, 3, 4)),
        )
        for ((index, payload) in valid.withIndex()) {
            file.writeBytes(testRuleSetBytes(4, payload))
            assertTrue(isValidRuleSet(file), "valid case=$index")
        }
        val invalid = listOf(
            itemPayload(22, octets(1, 4, 192, 0, 2, 1, 33)),
            itemPayload(22, octets(1, 16) + ByteArray(16) + octets(129)),
            itemPayload(22, octets(1, 0)),
            itemPayload(5, octets(1, 0, 0, 0, 0, 0, 0, 0, 1, 4, 1, 2, 3, 5, 4, 1, 2, 3, 4)),
        )
        for ((index, payload) in invalid.withIndex()) {
            file.writeBytes(testRuleSetBytes(4, payload))
            assertFalse(isValidRuleSet(file), "invalid case=$index")
        }
    }

    @Test
    fun `short files and a root path cannot be cache entries`() {
        assertFalse(isUnlinkedEntry(directory.toPath().root.toFile()))
        val cache = RuleSetValidationCache()
        for (size in 0..7) {
            file.writeBytes(ByteArray(size))
            assertFalse(isValidRuleSet(file), "size=$size")
            assertFalse(cache.isValid(file), "size=$size")
        }
    }

    @Test
    fun `unknown rule types and items and invalid boolean values never enter the cache`() {
        val cache = RuleSetValidationCache()
        val invalid = listOf(
            octets(1, 2), // Unknown rule type.
            octets(1, 1, 2), // Unknown logical mode.
            octets(1, 0, 1, 1, 1, 97, 255, 2), // Invalid default invert.
            octets(1, 1, 0, 1) + testDefaultRuleBytes() + octets(2), // Invalid logical invert.
            octets(1, 0, 23, 255, 0), // Unknown item outside the field mask.
        )
        for ((index, payload) in invalid.withIndex()) {
            file.writeBytes(testRuleSetBytes(4, payload))
            assertFalse(isValidRuleSet(file), "case=$index")
            assertFalse(cache.isValid(file), "case=$index")
            assertFalse(cache.isValid(file), "repeated case=$index")
        }
        file.writeBytes(testRuleSetBytes())
        assertTrue(cache.isValid(file))
    }

    @Test
    fun `matching content digest cannot make an invalid envelope trusted`() {
        val cache = RuleSetValidationCache()
        val valid = testRuleSetBytes()
        val invalid = valid.copyOf().also { it[3] = 5 }
        file.writeBytes(invalid)
        assertFalse(cache.isValid(file))
        assertFalse(cache.isValid(file))

        file.writeBytes(valid)
        assertTrue(cache.isValid(file))
        file.writeBytes(invalid)
        assertFalse(cache.isValid(file))
    }

    @Test
    fun `rejects empty sets and later corrupt or incompatible rules`() {
        val validRule = testDefaultRuleBytes()
        val cases = listOf(
            Triple("empty set", 4, octets(0)),
            Triple("invalid second rule", 4, octets(2) + validRule + octets(2)),
            Triple("empty nested rule after valid child", 4, octets(1, 1, 0, 2) + validRule + octets(1, 0, 0)),
            Triple("duplicate field after valid condition", 4, octets(1, 0, 19, 19, 255, 0)),
            Triple("incompatible field after valid condition", 2, octets(1, 0, 1, 1, 1, 97, 19, 255, 0)),
        )
        val cache = RuleSetValidationCache()
        for ((name, version, payload) in cases) {
            file.writeBytes(testRuleSetBytes(version, payload))
            assertFalse(isValidRuleSet(file), name)
            assertFalse(cache.isValid(file), name)
            assertFalse(cache.isValid(file), "repeated $name")
        }
    }

    private fun itemPayload(item: Int, data: ByteArray): ByteArray = octets(1, 0, item) + data + octets(255, 0)

    private fun matcher(leaves: List<Long>, bitmap: List<Long>, labels: ByteArray): ByteArray =
        octets(0, leaves.size) + leaves.flatMap(::wordBytes).toByteArray() +
            octets(bitmap.size) + bitmap.flatMap(::wordBytes).toByteArray() + octets(labels.size) + labels

    private fun wordBytes(word: Long): List<Byte> =
        (7 downTo 0).map { shift -> (word ushr (shift * 8)).toByte() }

    private fun octets(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    private val upstreamVectors = listOf(
        // KaringX/karing-ruleset, geo/geoip/private.srs, Git blob f825d93c0bd534181b9ff93590b268692c83a639.
        "U1JTAnjaXI4xSgNRGITnD4NFIPjQVshWXkD7eANbuxTuBTzB5h5eIIEcIJ1PkDRewoPojowL8vafYhhm" +
            "vzf/Bi4Ck25oJyRx6bR06h8A9oPEwd3g7jACPIwSjwXgcS2x+msFnBZOC7GuP2AT6/07bGJ9eoZNrHu/" +
            "2Es8XwE8Xzvd9bCJn3iBTfzysiQVJOUiCnq9zommmDZcRCZC/yqRr0Tz/o/oElK6aAYmYnVKxOo0I247" +
            "PO5aYioaYqN0ZaPL+ZVt/tMtNCe+M/GjRIy7RIxviVDeUBZ+AwAA///vr9Xi",
        // KaringX/karing-ruleset, geo/geosite/telegram.srs, Git blob cdf5f90435731994c18008bc99dd3749b92ce80c.
        "U1JTAnjaLMs9TkMxEARgPxQJtKegRoovQocwSFRYfoMTxX+sNwioXkFFlTPQsYiSO+QCOQWHAIXwFVPM" +
            "aAZzZGaTOTUHMzMZYzbLl5PZ7fDfDdtjfVNV3UyX+nnxeqbq/ui7c+5Gdec+dJ/OfV2vdHfu3OH3fbUd" +
            "EBe5PTyFXFrlVhvY22rHaoMfa8vyaKu13lor3ZP4kBe5cGPpUYJlit03P9ZYUbpIQY4Aew4CEaAQ2COl" +
            "yHFOaVWyQJacAERkdMSSyxghkih5QfA1VwshApjGwqGG50QiUeodBV6CaA7a72spifo9jVhTECL6Mb8B" +
            "AAD//yTOaHk=",
    )
}

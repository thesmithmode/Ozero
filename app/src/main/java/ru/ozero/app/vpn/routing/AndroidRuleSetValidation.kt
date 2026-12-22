package ru.ozero.app.vpn.routing

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

// sing-box 1.13.12 supports SRS versions 1 through 4.
// Validate the compressed envelope before publishing. sing-box still validates individual rules.
internal fun isValidRuleSet(file: File): Boolean {
    if (!file.isFile || file.length() !in 8L..AndroidRuleSetStore.MAX_RULE_SET_BYTES.toLong()) return false
    return try {
        file.inputStream().buffered().use(::validEnvelope)
    } catch (_: IOException) {
        false
    }
}

private fun validEnvelope(input: InputStream): Boolean {
    if (input.read() != 'S'.code || input.read() != 'R'.code || input.read() != 'S'.code) return false
    if (input.read() !in 1..4) return false
    val inflater = Inflater()
    return try {
        val decoded = InflaterInputStream(input, inflater, 8192)
        validPayload(decoded) && inflater.finished() && inflater.remaining == 0 && input.read() == -1
    } finally {
        inflater.end()
    }
}

private fun validPayload(input: InputStream): Boolean {
    val ruleCount = readRuleCount(input) ?: return false
    if (ruleCount == 0L) return false
    val firstType = input.read()
    if (firstType !in 0..1) return false
    val buffer = ByteArray(8192)
    var bytes = 1L
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        bytes += count
        if (bytes > MAX_DECODED_BYTES) return false
    }
    // A default rule contains a type, a terminator and an invert flag.
    return bytes >= ruleCount * 3
}

private fun readRuleCount(input: InputStream): Long? {
    var result = 0L
    for (shift in 0..28 step 7) {
        val byte = input.read()
        if (byte < 0) return null
        result = result or ((byte and 0x7f).toLong() shl shift)
        if (result > MAX_RULE_COUNT) return null
        if (byte and 0x80 == 0) return result
    }
    return null
}

private const val MAX_RULE_COUNT = 5_000_000L
private const val MAX_DECODED_BYTES = 256L * 1024 * 1024

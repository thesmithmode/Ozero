package ru.ozero.desktop.engines.urnetwork

internal object UrnetworkBase58 {
    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private const val BASE_58 = 58
    private const val BASE_256 = 256
    private val indices = IntArray(BASE_256) { -1 }.apply {
        ALPHABET.forEachIndexed { index, char -> this[char.code] = index }
    }

    fun encode(input: ByteArray): String {
        if (input.isEmpty()) return ""
        var zeros = 0
        while (zeros < input.size && input[zeros].toInt() == 0) zeros++
        val work = input.copyOf()
        val encoded = CharArray(input.size * 2)
        var outputStart = encoded.size
        var inputStart = zeros
        while (inputStart < work.size) {
            encoded[--outputStart] = ALPHABET[divide(work, inputStart, BASE_256, BASE_58)]
            if (work[inputStart].toInt() == 0) inputStart++
        }
        while (outputStart < encoded.size && encoded[outputStart] == ALPHABET[0]) outputStart++
        repeat(zeros) { encoded[--outputStart] = ALPHABET[0] }
        return String(encoded, outputStart, encoded.size - outputStart)
    }

    private fun divide(number: ByteArray, firstDigit: Int, base: Int, divisor: Int): Int {
        var remainder = 0
        for (index in firstDigit until number.size) {
            val digit = number[index].toInt() and 0xff
            val value = remainder * base + digit
            number[index] = (value / divisor).toByte()
            remainder = value % divisor
        }
        return remainder
    }
}

package ru.ozero.desktop.engines.byedpi

/**
 * Safe tokenization/validation for ByeDPI CLI settings.
 *
 * This code never invokes a shell and does not imply that a desktop ByeDPI runtime is installed.
 */
object ByeDpiDesktopArguments {
    private const val MAX_COMMAND_LENGTH = 16_384

    private val detachedValueOptions = setOf(
        "-n", "--fake", "--ttl", "--split", "--disorder",
        "-a", "-d", "-e", "-f", "-m", "-o", "-p", "-q", "-r", "-s", "-t", "-O", "-R",
    )

    /**
     * Returns a validated argument vector, or null when syntax is unsupported/invalid.
     * The existing UI syntax is whitespace-delimited; shell quoting/expansion is not accepted.
     */
    fun parse(command: String): List<String>? {
        if (command.length > MAX_COMMAND_LENGTH || command.any { it == '\u0000' }) return null
        val tokens = command.trim().split(Regex("\\s+")).filter(String::isNotBlank)
        if (tokens.isEmpty()) return null

        var expectedValueFor: String? = null
        for (token in tokens) {
            if (token.contains("{") || token.contains("}") || token.contains("\"") || token.contains("'")) {
                return null
            }
            val pending = expectedValueFor
            if (pending != null) {
                if (!isValueValid(pending, token)) return null
                expectedValueFor = null
                continue
            }

            when {
                token.startsWith("--") -> {
                    if (!isLongOptionValid(token)) return null
                    if (!token.contains("=") && token in detachedValueOptions) {
                        expectedValueFor = token
                    }
                }
                token.startsWith("-") -> {
                    if (!isFlagToken(token)) return null
                    if (token in detachedValueOptions) expectedValueFor = token
                }
                else -> return null
            }
        }
        if (expectedValueFor != null) return null
        return tokens.toList()
    }

    private fun isValueValid(option: String, token: String): Boolean = when (option) {
        "-n" -> isDomainValue(token)
        "--fake" -> token.toIntOrNull() != null
        "--ttl" -> token.toIntOrNull()?.let { it >= 0 } == true
        "--split", "--disorder" -> isModifierValue(token) && !token.startsWith("-")
        "-a", "-d", "-e", "-f", "-m", "-o", "-p", "-q", "-r", "-s", "-t", "-O", "-R" ->
            isModifierValue(token) && !token.startsWith("-")
        else -> token.isNotBlank()
    }

    private fun isLongOptionValid(token: String): Boolean {
        val rawName = token.substringBefore('=')
        if (rawName.length <= 2 || !rawName.drop(2).all { it.isLowerCase() || it.isDigit() || it == '-' }) {
            return false
        }
        if (!token.contains("=")) return true
        val value = token.substringAfter('=')
        if (value.isBlank()) return false
        return if (rawName in detachedValueOptions) isValueValid(rawName, value) else true
    }

    private fun isFlagToken(token: String): Boolean {
        if (token.length < 2 || token.any(Char::isWhitespace)) return false
        if (token == "-K" || token == "-S" || token == "-Y") return true
        return when (token[1]) {
            'A' -> token.length > 2 && token.drop(2).all { it in "ntrs,c" }
            'K' -> token.length > 2 && token.drop(2).all { it in "tuh," }
            'Q' -> token == "-Qr"
            'M' -> token.length > 2 && token.drop(2).all { it in "hdr," }
            'l' -> token.startsWith("-l:")
            'a', 'd', 'e', 'f', 'm', 'o', 'p', 'q', 'r', 's', 't', 'O', 'R' ->
                token.length == 2 || token.length > 2 && token.drop(2).all(::isAttachedValueChar)
            else -> false
        }
    }

    private fun isDomainValue(token: String): Boolean =
        token.isNotBlank() && !token.startsWith("-") &&
            token.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }

    private fun isModifierValue(token: String): Boolean =
        token.isNotBlank() && token.all(::isAttachedValueChar)

    private fun isAttachedValueChar(ch: Char): Boolean =
        ch.isLetterOrDigit() || ch == '-' || ch == '+' || ch == ':' || ch == ',' || ch == '.'
}

package ru.ozero.desktop.engines.byedpi

import java.util.Locale

/**
 * Tokenization and allowlist validation for the desktop CIADPI CLI.
 *
 * Arguments are passed directly to [ProcessBuilder], never through a shell. The listener
 * options, daemon/file options, and options that could make startup print-and-exit are
 * intentionally excluded; the adapter supplies the loopback listener itself.
 */
object ByeDpiDesktopArguments {
    private const val MAX_COMMAND_LENGTH = 16_384
    private const val MAX_TOKEN_COUNT = 256

    private enum class ValueKind {
        SIGNED_INTEGER,
        NON_NEGATIVE_INTEGER,
        POSITIVE_INTEGER,
        POSITION,
        DOMAIN,
        AUTO_EVENTS,
        PROTOCOLS,
        HTTP_MODIFIERS,
        INLINE_FAKE_DATA,
        INLINE_HOSTS,
        INLINE_IPSET,
        FAKE_TLS_MODIFIER,
        PORT_RANGE,
        ROUND,
        AUTO_MODE,
    }

    private data class OptionSpec(
        val valueKind: ValueKind? = null,
        val linuxOnly: Boolean = false,
    )

    private data class ParsedToken(
        val arguments: List<String>,
        val consumedValue: Boolean = false,
    )

    private val shortOptions = mapOf(
        'N' to OptionSpec(),
        'X' to OptionSpec(),
        'U' to OptionSpec(),
        'G' to OptionSpec(),
        'A' to OptionSpec(ValueKind.AUTO_EVENTS),
        'F' to OptionSpec(linuxOnly = true),
        'S' to OptionSpec(linuxOnly = true),
        'Y' to OptionSpec(linuxOnly = true),
        'a' to OptionSpec(ValueKind.NON_NEGATIVE_INTEGER),
        'b' to OptionSpec(ValueKind.POSITIVE_INTEGER),
        'c' to OptionSpec(ValueKind.POSITIVE_INTEGER),
        'd' to OptionSpec(ValueKind.POSITION),
        'e' to OptionSpec(ValueKind.SIGNED_INTEGER),
        'f' to OptionSpec(ValueKind.POSITION),
        'g' to OptionSpec(ValueKind.NON_NEGATIVE_INTEGER),
        'H' to OptionSpec(ValueKind.INLINE_HOSTS),
        'j' to OptionSpec(ValueKind.INLINE_IPSET),
        'K' to OptionSpec(ValueKind.PROTOCOLS),
        'l' to OptionSpec(ValueKind.INLINE_FAKE_DATA),
        'L' to OptionSpec(ValueKind.AUTO_MODE),
        'M' to OptionSpec(ValueKind.HTTP_MODIFIERS),
        'm' to OptionSpec(ValueKind.NON_NEGATIVE_INTEGER),
        'n' to OptionSpec(ValueKind.DOMAIN),
        'o' to OptionSpec(ValueKind.POSITION),
        'q' to OptionSpec(ValueKind.POSITION),
        'Q' to OptionSpec(ValueKind.FAKE_TLS_MODIFIER),
        'r' to OptionSpec(ValueKind.POSITION),
        'R' to OptionSpec(ValueKind.ROUND),
        's' to OptionSpec(ValueKind.POSITION),
        't' to OptionSpec(ValueKind.POSITIVE_INTEGER),
        'u' to OptionSpec(ValueKind.NON_NEGATIVE_INTEGER),
        'V' to OptionSpec(ValueKind.PORT_RANGE),
    )

    private val longOptions = mapOf(
        "no-domain" to shortOptions.getValue('N'),
        "no-ipv6" to shortOptions.getValue('X'),
        "no-udp" to shortOptions.getValue('U'),
        "http-connect" to shortOptions.getValue('G'),
        "tfo" to shortOptions.getValue('F'),
        "md5sig" to shortOptions.getValue('S'),
        "drop-sack" to shortOptions.getValue('Y'),
        "udp-fake" to shortOptions.getValue('a'),
        "buf-size" to shortOptions.getValue('b'),
        "max-conn" to shortOptions.getValue('c'),
        "disorder" to shortOptions.getValue('d'),
        "oob-data" to shortOptions.getValue('e'),
        "fake" to shortOptions.getValue('f'),
        "def-ttl" to shortOptions.getValue('g'),
        "hosts" to shortOptions.getValue('H'),
        "ipset" to shortOptions.getValue('j'),
        "proto" to shortOptions.getValue('K'),
        "fake-data" to shortOptions.getValue('l'),
        "auto-mode" to shortOptions.getValue('L'),
        "mod-http" to shortOptions.getValue('M'),
        "tlsminor" to shortOptions.getValue('m'),
        "fake-sni" to shortOptions.getValue('n'),
        "oob" to shortOptions.getValue('o'),
        "disoob" to shortOptions.getValue('q'),
        "fake-tls-mod" to shortOptions.getValue('Q'),
        "tlsrec" to shortOptions.getValue('r'),
        "round" to shortOptions.getValue('R'),
        "split" to shortOptions.getValue('s'),
        "ttl" to shortOptions.getValue('t'),
        "cache-ttl" to shortOptions.getValue('u'),
        "pf" to shortOptions.getValue('V'),
        "auto" to shortOptions.getValue('A'),
    )

    /**
     * Returns a validated argument vector or null if a token is unsupported or unsafe.
     * Input is intentionally whitespace-delimited; shell quoting and expansion are not
     * performed. Quotes are accepted only as literal bytes in an inline `-l:` fake packet.
     */
    fun parse(command: String): List<String>? {
        val tokens = tokenize(command) ?: return null
        val linux = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT).contains("linux")
        return parseTokens(tokens, linux)
    }

    // A saved library may be moved between Linux and Windows. This only
    // validates dormant data; every executable use still goes through parse().
    internal fun parseSavedCommand(command: String): List<String>? =
        tokenize(command)?.let { parseTokens(it, linux = true) }

    private fun tokenize(command: String): List<String>? {
        if (command.length > MAX_COMMAND_LENGTH || command.any(Char::isISOControl)) return null
        val tokens = command.trim().split(Regex("\\s+")).filter(String::isNotBlank)
        return tokens.takeIf { it.isNotEmpty() && it.size <= MAX_TOKEN_COUNT }
    }

    private fun parseTokens(tokens: List<String>, linux: Boolean): List<String>? {
        val parsed = ArrayList<String>(tokens.size)
        var index = 0
        while (index < tokens.size) {
            val parsedToken = parseToken(tokens, index, linux) ?: return null
            parsed += parsedToken.arguments
            if (parsedToken.consumedValue) index++
            index++
        }
        return parsed
    }

    private fun parseToken(tokens: List<String>, index: Int, linux: Boolean): ParsedToken? {
        val token = tokens[index]
        return when {
            token.startsWith("--") -> parseLongOption(token, tokens, index, linux)
            token.startsWith('-') -> parseShortOption(token, tokens, index, linux)
            else -> null
        }
    }

    private fun parseLongOption(
        token: String,
        tokens: List<String>,
        index: Int,
        linux: Boolean,
    ): ParsedToken? {
        val equals = token.indexOf('=')
        val name = if (equals >= 0) token.substring(2, equals) else token.substring(2)
        val spec = longOptions[name] ?: return null
        val attachedValue = if (equals >= 0) token.substring(equals + 1) else null
        return parseOption(token, spec, attachedValue, tokens, index, linux)
    }

    private fun parseShortOption(
        token: String,
        tokens: List<String>,
        index: Int,
        linux: Boolean,
    ): ParsedToken? {
        if (token.length < 2) return null
        val spec = shortOptions[token[1]] ?: return null
        val attachedValue = token.substring(2).takeIf(String::isNotEmpty)
        return parseOption(token, spec, attachedValue, tokens, index, linux)
    }

    private fun parseOption(
        token: String,
        spec: OptionSpec,
        attachedValue: String?,
        tokens: List<String>,
        index: Int,
        linux: Boolean,
    ): ParsedToken? {
        if (spec.linuxOnly && !linux) return null
        if (attachedValue != null) {
            return if (hasValidValue(spec, attachedValue)) ParsedToken(listOf(token)) else null
        }
        val kind = spec.valueKind ?: return ParsedToken(listOf(token))
        val value = tokens.getOrNull(index + 1) ?: return null
        return if (isValueValid(kind, value)) {
            ParsedToken(listOf(token, value), consumedValue = true)
        } else {
            null
        }
    }

    private fun hasValidValue(spec: OptionSpec, value: String): Boolean =
        spec.valueKind?.let { isValueValid(it, value) } == true

    private fun isValueValid(kind: ValueKind, value: String): Boolean = when (kind) {
        ValueKind.SIGNED_INTEGER -> integerInRange(value, -128..255)
        ValueKind.NON_NEGATIVE_INTEGER -> integerInRange(value, 0..Int.MAX_VALUE)
        ValueKind.POSITIVE_INTEGER -> integerInRange(value, 1..Int.MAX_VALUE)
        ValueKind.POSITION -> POSITION.matches(value)
        ValueKind.ROUND -> ROUND.matches(value)
        ValueKind.DOMAIN -> isDomain(value)
        ValueKind.AUTO_EVENTS -> hasCommaSeparatedCharacters(value, "trsnc")
        ValueKind.PROTOCOLS -> hasCommaSeparatedCharacters(value, "thui")
        ValueKind.HTTP_MODIFIERS -> hasCommaSeparatedCharacters(value, "hdr")
        ValueKind.INLINE_FAKE_DATA -> isInlineValue(value) { it.code in VISIBLE_ASCII }
        ValueKind.INLINE_HOSTS -> isInlineValue(value) { it.isLetterOrDigit() || it in ".- " }
        ValueKind.INLINE_IPSET -> isInlineValue(value) { it.isLetterOrDigit() || it in ".,:/ " }
        ValueKind.FAKE_TLS_MODIFIER -> value == "r"
        ValueKind.PORT_RANGE -> PORT_RANGE.matches(value)
        ValueKind.AUTO_MODE -> value.length == 1 && value[0] in '0'..'3'
    }

    private fun integerInRange(value: String, range: IntRange): Boolean =
        value.toIntOrNull()?.let(range::contains) == true

    private fun hasCommaSeparatedCharacters(value: String, allowed: String): Boolean =
        value.isNotEmpty() &&
            !value.startsWith(',') &&
            ",," !in value &&
            value.split(',').dropLastWhile(String::isEmpty).all { group -> group.all { it in allowed } }

    private fun isInlineValue(value: String, isAllowed: (Char) -> Boolean): Boolean {
        if (!value.startsWith(':')) return false
        val content = value.drop(1)
        return content.isNotEmpty() && content.all(isAllowed)
    }

    internal fun isDomain(value: String): Boolean {
        if (value.length !in 1..253 || value.startsWith('.') || value.endsWith('.')) return false
        return value.split('.').all { label ->
            label.length in 1..63 &&
                !label.startsWith('-') &&
                !label.endsWith('-') &&
                label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }
        }
    }

    private val POSITION = Regex("-?[0-9]+(?::[0-9]+:[0-9]+)?(?:\\+[A-Za-z]+)?")
    private val ROUND = Regex("[0-9]+(?:-[0-9]+)?")
    private val PORT_RANGE = Regex("[0-9]+(?:-[0-9]+)?")
    private val VISIBLE_ASCII = 0x21..0x7e
}

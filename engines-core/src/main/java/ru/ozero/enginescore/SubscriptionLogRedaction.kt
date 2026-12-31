package ru.ozero.enginescore

internal object SubscriptionLogRedaction {
    // Commas, semicolons and apostrophes are valid URI sub-delimiters (RFC 3986 §2.2).
    val httpUrl = Regex("""(?i)\bhttps?://[^\s"<>]++""")

    // Consume a complete quoted value, including escaped quotes. An unfinished quote ends at the record boundary.
    const val FIELD_VALUE =
        """(?:"(?:\\[^\r\n]|[^"\\\r\n])*+"|'(?:\\[^\r\n]|[^'\\\r\n])*+'|"[^\r\n]*+|'[^\r\n]*+|[^\s,;]++)"""

    // A standalone cookie assignment may be followed by unrelated fields on the same line.
    private val cookieHeader = Regex(
        """(?i)\b((?:set-)?cookie)[ \t]*+(?::[^\r\n]*+|=[ \t]*+[^;\s]++(?:[ \t]*+;[ \t]*+[^;\s]++)++)""",
    )
    private val usageHeader = Regex("""(?i)\b(Subscription-Userinfo)[ \t]*+[:=][^\r\n]*+""")
    private val profileField = Regex(
        """(?i)("(?:${JournalFields.PROFILE})"[ \t]*+:[ \t]*+")""" +
            """(?:\\[^\r\n]|[^"\\\r\n])*+""",
    )
    private val hostArray = Regex(
        JournalFields.HOST_ARRAY +
            """(?:${JournalFields.ARRAY_CONTENT}]|[^\r\n]*?(?=[ \t]++HTTP(?:/\S+)? \d{3}\b|\r|\n|$))""",
    )

    fun maskFields(text: String): String = text
        .replace(hostArray, "\"host\":\"<redacted>\"")
        .replace(cookieHeader, "\$1=<redacted>")
        .replace(usageHeader, "\$1 <redacted>")
        .replace(profileField, "\$1<redacted>")
}

/** Used by the Android and desktop journal readers before they split or truncate records. */
object JournalFields {
    internal const val SECRET =
        "authorization|auth|cookie|credential|token|password|username|tag|uuid|private[_-]?key|" +
            "public[_-]?key|short[_-]?id|reality[_-]?key|key|headers|access[_-]?token|endpoint_pub_key|license"
    internal const val ADDRESS =
        "host|hostname|server|server[_-]?(?:address|name)|sni|address|ipv[46]|endpoint_(?:h2_)?v[46]|service_name"
    internal const val PROFILE = "$SECRET|$ADDRESS|id|path"
    internal const val HOST_ARRAY = """(?i)"host"[ \t]*+:[ \t]*+\["""
    internal const val ARRAY_CONTENT = """(?:"(?:\\[^\r\n]|[^"\\\r\n])*+"|[^"\]\r\n]++)*+"""
    private const val FIELD = """(?i)\b(?:$PROFILE|subscription-userinfo)["']?[ \t]*+[:=]"""
    private val header = Regex(FIELD)
    private val missingValue = Regex(FIELD + """[ \t]*+(?:(?:Bearer|Basic)[ \t]*+)?$""")
    private val openArray = Regex(HOST_ARRAY + ARRAY_CONTENT + "$")
    private val arrayEnd = Regex("^$ARRAY_CONTENT]")

    fun hasHeader(line: String): Boolean = header.containsMatchIn(line)
    fun needsValue(line: String): Boolean = missingValue.containsMatchIn(line)
    fun startsHostArray(line: String): Boolean = openArray.containsMatchIn(line)
    fun afterHostArray(line: String): String? = arrayEnd.find(line)?.let { line.substring(it.range.last + 1) }
}

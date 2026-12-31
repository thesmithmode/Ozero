package ru.ozero.corebackup

import org.json.JSONObject

// Android optString converts JSONObject.NULL to the literal string "null".
internal fun JSONObject.nonEmptyStringOrNull(key: String): String? =
    if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }

internal fun JSONObject.intOrNull(key: String): Int? = if (has(key)) getInt(key) else null

internal fun JSONObject.floatOrNull(key: String): Float? =
    if (has(key)) getDouble(key).toFloat() else null

internal fun JSONObject.booleanOrNull(key: String): Boolean? = if (has(key)) {
    getBoolean(key)
} else {
    null
}

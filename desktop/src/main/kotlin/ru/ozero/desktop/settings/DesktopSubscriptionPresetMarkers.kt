package ru.ozero.desktop.settings

import java.io.IOException
import org.json.JSONObject

internal fun decodePresetKeys(root: JSONObject): Set<String> {
    if (!root.has("presetKeys")) return emptySet()
    val array = root.optJSONArray("presetKeys") ?: throw IOException("Invalid preset markers")
    if (array.length() > 1024) throw IOException("Too many preset markers")
    return buildSet {
        for (index in 0 until array.length()) {
            if (!add(decodePresetKey(array.opt(index)))) throw IOException("Invalid preset marker")
        }
    }
}

internal fun decodePresetKey(value: Any?): String {
    val key = value as? String ?: throw IOException("Invalid preset marker")
    if (!key.matches(Regex("[0-9a-f]{64}|builtin:[a-z0-9][a-z0-9._-]{0,63}:[a-z0-9][a-z0-9._-]{0,63}"))) {
        throw IOException("Invalid preset marker")
    }
    return key
}

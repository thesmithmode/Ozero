package ru.ozero.desktop.settings

import java.io.IOException
import java.util.Properties

internal object DesktopPreferencesChainIds {
    fun read(properties: Properties, key: String, strict: Boolean, isIdentifier: (String) -> Boolean): List<String> =
        properties.getProperty(key)
            ?.split(',')
            ?.takeIf { ids ->
                ids.size <= MAX_SINGBOX_CHAIN_PROFILES &&
                    ids.all(isIdentifier) &&
                    ids.distinct().size == ids.size
            }
            ?: if (strict && properties.containsKey(key)) {
                throw IOException("Desktop preferences backup has an invalid sing-box chain")
            } else {
                emptyList()
            }
}

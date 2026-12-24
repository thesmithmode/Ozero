package ru.ozero.enginesingbox

import ru.ozero.enginescore.PersistentLoggers

/** Preserve Android diagnostics while the same pure routed probe is also compiled on desktop. */
fun logAndroidRoutedProbe(message: String, warning: Boolean) {
    if (warning) {
        PersistentLoggers.warn("SingboxRoutedProbe", message)
    } else {
        PersistentLoggers.debug("SingboxRoutedProbe", message)
    }
}

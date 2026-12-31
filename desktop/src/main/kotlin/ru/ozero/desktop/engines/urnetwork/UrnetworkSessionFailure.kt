package ru.ozero.desktop.engines.urnetwork

import java.io.IOException

/** Retains diagnostics without exposing their text through Throwable cause traversal. */
internal class UrnetworkSessionFailure(
    message: String,
    @Transient val original: Throwable,
) : IOException(message)

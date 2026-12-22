package ru.ozero.desktop.engines.masque

import java.nio.file.Files
import java.nio.file.Path

internal fun publishTestMasqueReady(marker: Path) {
    Files.writeString(marker.resolveSibling("${marker.fileName}.revision"), "a".repeat(32))
    Files.writeString(marker, "ready")
}

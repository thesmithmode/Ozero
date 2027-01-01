package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID

internal fun readGfVpnFixtureUuid(path: Path): String {
    require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) { "Missing isolated gfVPN fixture identity." }
    val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(37) }
    require(bytes.size == 36) { "Invalid isolated gfVPN fixture identity size." }
    val identity = bytes.toString(Charsets.US_ASCII)
    val parsed = runCatching { UUID.fromString(identity) }.getOrNull()
    require(parsed != null && parsed.version() == 4 && parsed.variant() == 2 && parsed.toString() == identity) {
        "Invalid isolated gfVPN fixture identity."
    }
    return identity
}

package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

internal const val MAX_LINUX_UID = 0xFFFF_FFFFL

internal fun currentLinuxUid(statusPath: Path = Path.of("/proc/self/status")): Long {
    val uid = Files.newBufferedReader(statusPath).useLines { lines ->
        lines.firstOrNull { it.startsWith("Uid:") }
            ?.substringAfter(':')
            ?.trim()
            ?.split(Regex("\\s+"))
            ?.firstOrNull()
            ?.takeIf { it.matches(Regex("[0-9]+")) }
            ?.toLongOrNull()
    }
    return uid?.takeIf { it in 0..MAX_LINUX_UID } ?: throw IOException("Linux process UID is unavailable")
}

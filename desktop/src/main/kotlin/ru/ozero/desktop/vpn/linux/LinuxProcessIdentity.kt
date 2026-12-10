package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

internal fun currentLinuxUid(statusPath: Path = Path.of("/proc/self/status")): Long {
    val uid = Files.newBufferedReader(statusPath).useLines { lines ->
        lines.firstOrNull { it.startsWith("Uid:") }
            ?.substringAfter(':')
            ?.trimStart()
            ?.takeWhile(Char::isDigit)
            ?.toLongOrNull()
    }
    return uid?.takeIf { it in 0..0xFFFF_FFFFL } ?: throw IOException("Linux process UID is unavailable")
}

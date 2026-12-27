package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.util.Properties
import ru.ozero.app.ui.settings.engines.SharedTrafficDay

/** Daily deltas of the account's cumulative shared traffic, as on Android. */
internal class UrnetworkDesktopTrafficHistory(
    private val file: Path = DesktopPaths.current.preferences().resolveSibling("urnetwork-traffic.properties"),
) {
    fun load(today: LocalDate = LocalDate.now()): List<SharedTrafficDay> {
        val properties = read()
        return (29 downTo 0).map { offset ->
            val date = today.minusDays(offset.toLong())
            SharedTrafficDay(date, properties.getProperty(date.toString())?.toLongOrNull()?.coerceAtLeast(0) ?: 0)
        }
    }

    fun record(cumulative: Long, today: LocalDate = LocalDate.now()) {
        require(cumulative >= 0)
        val properties = read()
        val previous = properties.getProperty(LAST)?.toLongOrNull() ?: -1
        val delta = when {
            previous < 0 -> 0
            cumulative < previous -> cumulative
            else -> cumulative - previous
        }
        if (delta > 0) {
            val key = today.toString()
            val current = properties.getProperty(key)?.toLongOrNull()?.coerceAtLeast(0) ?: 0
            properties.setProperty(
                key,
                (if (Long.MAX_VALUE - current < delta) Long.MAX_VALUE else current + delta).toString(),
            )
        }
        properties.stringPropertyNames().filter { it != LAST }.forEach { key ->
            val date = runCatching { LocalDate.parse(key) }.getOrNull()
            if (date == null || date.isBefore(today.minusDays(35))) properties.remove(key)
        }
        properties.setProperty(LAST, cumulative.toString())
        val directory = requireNotNull(file.toAbsolutePath().parent)
        Files.createDirectories(directory)
        val temporary = DesktopPrivateFiles.temporary(directory, ".urnetwork-traffic-", ".tmp")
        try {
            Files.newOutputStream(temporary).use { properties.store(it, null) }
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun read(): Properties = Properties().apply {
        val bytes = DesktopPrivateFiles.snapshot(file, 16 * 1024, "URnetwork traffic history") ?: return@apply
        bytes.inputStream().use { load(it) }
    }

    private companion object {
        const val LAST = "last_cumulative"
    }
}

package ru.ozero.desktop.settings

import java.nio.file.Path

/** A running program offered by the process picker of the routing group editor. */
data class DesktopRunningProcess(val name: String, val path: String)

/** Lists programs of the current machine for per-process routing rules. */
object DesktopRunningProcesses {
    fun list(): List<DesktopRunningProcess> =
        from(ProcessHandle.allProcesses().iterator().asSequence().mapNotNull { it.info().command().orElse(null) })

    /** Distinct programs by absolute path, sorted by file name. */
    fun from(commands: Sequence<String>): List<DesktopRunningProcess> = commands
        .filter { it.isNotBlank() }
        .mapNotNull { command ->
            val path = runCatching { Path.of(command) }.getOrNull()?.takeIf { it.isAbsolute } ?: return@mapNotNull null
            val name = path.fileName?.toString()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            DesktopRunningProcess(name, path.toString())
        }
        .distinctBy { it.path }
        .sortedWith(compareBy({ it.name.lowercase() }, { it.path }))
        .toList()
}

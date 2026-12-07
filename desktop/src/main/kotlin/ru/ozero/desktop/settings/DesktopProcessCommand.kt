package ru.ozero.desktop.settings

/** Makes Linux child processes terminate when the desktop JVM exits unexpectedly. */
internal fun parentBoundCommand(command: List<String>): List<String> {
    require(command.isNotEmpty()) { "Process command must not be empty" }
    if (!System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) return command
    return listOf(SETPRIV, "--pdeathsig=TERM", "--") + command
}

private const val SETPRIV = "/usr/bin/setpriv"

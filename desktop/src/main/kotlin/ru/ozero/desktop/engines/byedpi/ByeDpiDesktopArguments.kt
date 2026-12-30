package ru.ozero.desktop.engines.byedpi

import ru.ozero.enginescore.ByeDpiPortableArguments

object ByeDpiDesktopArguments {
    fun parse(command: String): List<String>? = ByeDpiPortableArguments.parse(command)

    internal fun parseSavedCommand(command: String): List<String>? = ByeDpiPortableArguments.parseSavedCommand(command)

    internal fun isDomain(value: String): Boolean = ByeDpiPortableArguments.isDomain(value)
}

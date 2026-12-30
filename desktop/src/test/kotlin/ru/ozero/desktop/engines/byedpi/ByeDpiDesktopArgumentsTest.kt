package ru.ozero.desktop.engines.byedpi

import ru.ozero.enginescore.ByeDpiPortableArgumentsTest

class ByeDpiDesktopArgumentsTest : ByeDpiPortableArgumentsTest() {
    override fun parse(command: String): List<String>? = ByeDpiDesktopArguments.parse(command)
}

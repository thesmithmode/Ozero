package ru.ozero.desktop.engines.byedpi

import ru.ozero.enginescore.ByeDpiPortableArgumentsBoundaryTest

class ByeDpiDesktopArgumentsBoundaryTest : ByeDpiPortableArgumentsBoundaryTest() {
    override fun parse(command: String): List<String>? = ByeDpiDesktopArguments.parse(command)
}

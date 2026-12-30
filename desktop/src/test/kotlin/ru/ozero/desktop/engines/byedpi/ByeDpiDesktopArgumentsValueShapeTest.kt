package ru.ozero.desktop.engines.byedpi

import ru.ozero.enginescore.ByeDpiPortableArgumentsValueShapeTest

class ByeDpiDesktopArgumentsValueShapeTest : ByeDpiPortableArgumentsValueShapeTest() {
    override fun parse(command: String): List<String>? = ByeDpiDesktopArguments.parse(command)
}

package ru.ozero.desktop.engines.byedpi

import ru.ozero.enginescore.ByeDpiPortableArgumentsMatrixTest

class ByeDpiDesktopArgumentsMatrixTest : ByeDpiPortableArgumentsMatrixTest() {
    override fun parse(command: String): List<String>? = ByeDpiDesktopArguments.parse(command)
}

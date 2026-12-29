package ru.ozero.desktop

internal fun fixturePosixPath(vararg segments: String): String =
    (listOf("", "home", "fixture") + segments).joinToString("/")

package ru.ozero.desktop

import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

internal fun nonExecutableRegularFile(): Path {
    val file = Path.of(URI.create("jrt:/java.base/java/lang/Object.class"))
    check(Files.isRegularFile(file) && !Files.isExecutable(file))
    return file
}

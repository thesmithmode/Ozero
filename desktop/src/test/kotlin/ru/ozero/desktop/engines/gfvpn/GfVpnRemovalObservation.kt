package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Path

internal class GfVpnRemovalObservation(private val delete: (Path) -> Unit = { removeGfVpnRuntimeDirectory(it) }) {
    enum class Outcome { NOT_ENTERED, ENTERED, RETURNED, IO_DENIED, IO_FILESYSTEM, IO_OTHER, OTHER }

    var first = Outcome.NOT_ENTERED
        private set

    fun remove(directory: Path) {
        if (first != Outcome.NOT_ENTERED) return delete(directory)
        first = Outcome.ENTERED
        try {
            delete(directory)
            first = Outcome.RETURNED
        } catch (failure: Exception) {
            first = when (if (failure is UncheckedIOException) failure.cause else failure) {
                is AccessDeniedException -> Outcome.IO_DENIED
                is FileSystemException -> Outcome.IO_FILESYSTEM
                is IOException -> Outcome.IO_OTHER
                else -> Outcome.OTHER
            }
            throw failure
        }
    }
}

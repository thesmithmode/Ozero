package ru.ozero.desktop.engines.gfvpn

import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Comparator

private const val WINDOWS_RELEASE_RETRIES = 5
private const val WINDOWS_RELEASE_PAUSE_MS = 50L

/** Windows can retain a handle briefly after process exit. Retry only the original entries. */
internal fun removeGfVpnRuntimeDirectory(
    root: Path,
    windows: Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true),
    delete: (Path) -> Boolean = Files::deleteIfExists,
) {
    if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) return
    val entries = Files.walk(root).use { it.sorted(Comparator.reverseOrder()).toList() }
    var retries = if (windows) WINDOWS_RELEASE_RETRIES else 0
    for (entry in entries) {
        retries = deleteRuntimeEntry(entry, retries, delete)
    }
}

private fun deleteRuntimeEntry(entry: Path, remaining: Int, delete: (Path) -> Boolean): Int {
    var retries = remaining
    while (true) {
        try {
            delete(entry)
            return retries
        } catch (denied: AccessDeniedException) {
            throw denied
        } catch (failure: FileSystemException) {
            if (retries == 0) throw failure
            retries--
            waitForWindowsHandleRelease()
        }
    }
}

private fun waitForWindowsHandleRelease() {
    var interrupted = Thread.interrupted()
    try {
        Thread.sleep(WINDOWS_RELEASE_PAUSE_MS)
    } catch (_: InterruptedException) {
        interrupted = true
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}

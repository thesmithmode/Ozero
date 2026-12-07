package ru.ozero.desktop

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

internal class DesktopSingleInstanceLock private constructor(
    private val channel: FileChannel,
    private val lock: FileLock,
) : AutoCloseable {
    override fun close() {
        runCatching { lock.release() }
        channel.close()
    }

    companion object {
        fun acquire(path: Path): DesktopSingleInstanceLock? {
            Files.createDirectories(path.toAbsolutePath().normalize().parent)
            require(!Files.isSymbolicLink(path)) { "Desktop single-instance lock path must not be a symlink" }
            val channel = try {
                if ("posix" in path.fileSystem.supportedFileAttributeViews()) {
                    FileChannel.open(
                        path,
                        setOf(CREATE, WRITE, LinkOption.NOFOLLOW_LINKS),
                        PosixFilePermissions.asFileAttribute(
                            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                        ),
                    )
                } else {
                    FileChannel.open(path, setOf(CREATE, WRITE, LinkOption.NOFOLLOW_LINKS))
                }
            } catch (failure: IOException) {
                throw IOException("Could not acquire the desktop instance lock", failure)
            }
            return try {
                val lock = channel.tryLock()
                if (lock == null) {
                    channel.close()
                    null
                } else {
                    DesktopSingleInstanceLock(channel, lock)
                }
            } catch (_: OverlappingFileLockException) {
                channel.close()
                null
            } catch (failure: Throwable) {
                channel.close()
                throw failure
            }
        }
    }
}

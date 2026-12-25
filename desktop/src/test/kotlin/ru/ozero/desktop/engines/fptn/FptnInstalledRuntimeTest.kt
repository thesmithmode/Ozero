package ru.ozero.desktop.engines.fptn

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

@EnabledOnOs(OS.LINUX)
internal class FptnInstalledRuntimeTest {
    @TempDir
    lateinit var home: Path

    @Test
    fun `absent installation preserves developer runtime without reading any manifest`() {
        assertNull(validatedInstalledFptnRunner(home.resolve("missing"), { error("Unexpected manifest read") }))
    }

    @Test
    fun `installed exact manifest and both file digests resolve the packaged executable`() {
        val (directory, manifest) = fixture()
        val trusted = mutableListOf<Path>()
        val runner = validatedInstalledFptnRunner(directory, { manifest }) { path, folder ->
            trusted.add(path)
            check(if (folder) Files.isDirectory(path, NOFOLLOW_LINKS) else Files.isRegularFile(path, NOFOLLOW_LINKS))
        }
        assertEquals(directory.resolve("fptn-desktop-host"), runner)
        assertTrue(
            trusted.containsAll(
                listOf(
                    directory, directory.resolve("SHA256SUMS"),
                    directory.resolve("fptn-desktop-host"), directory.resolve("libfptn_desktop_host.so")
                )
            )
        )
    }

    @Test
    fun `installed changed manifest or library is refused instead of falling back`() {
        val (directory, manifest) = fixture()
        val library = directory.resolve("libfptn_desktop_host.so")
        Files.writeString(library, "wrong library")
        assertThrows(IllegalStateException::class.java) {
            validatedInstalledFptnRunner(directory, { manifest }) { _, _ -> }
        }
        Files.writeString(library, "synthetic library")
        Files.writeString(directory.resolve("SHA256SUMS"), "changed manifest")
        assertThrows(IllegalStateException::class.java) {
            validatedInstalledFptnRunner(directory, { manifest }) { _, _ -> }
        }
    }

    @Test
    fun `actual trusted path check refuses symlinks and user-writable directories`() {
        val writable = Files.createDirectory(home.resolve("writable"))
        Files.setPosixFilePermissions(writable, PosixFilePermissions.fromString("rwxrwxrwx"))
        assertThrows(IllegalStateException::class.java) { requireRootOwnedFptnPath(writable, true) }
        val regular = Files.writeString(home.resolve("ordinary"), "synthetic")
        val symlink = Files.createSymbolicLink(home.resolve("link"), regular)
        assertThrows(IllegalStateException::class.java) { requireRootOwnedFptnPath(symlink, false) }
        // A normal root-owned system directory is accepted, while a rootless
        // executor's remapped system directory must be refused just like any other.
        val system = Path.of("/usr")
        val uid = Files.getAttribute(system, "unix:uid", NOFOLLOW_LINKS) as Int
        if (uid == 0) {
            requireRootOwnedFptnPath(system, true)
        } else {
            assertThrows(IllegalStateException::class.java) { requireRootOwnedFptnPath(system, true) }
        }
    }

    private fun fixture(): Pair<Path, ByteArray> {
        val directory = Files.createDirectory(home.resolve("installed"))
        val runner = Files.writeString(directory.resolve("fptn-desktop-host"), "synthetic runner")
        val library = Files.writeString(directory.resolve("libfptn_desktop_host.so"), "synthetic library")
        Files.setPosixFilePermissions(runner, PosixFilePermissions.fromString("r-xr-xr-x"))
        val manifest = listOf(runner, library).joinToString(separator = "\n", postfix = "\n") {
            val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(it))
            "${HexFormat.of().formatHex(digest)}  ${it.fileName}"
        }.toByteArray()
        Files.write(directory.resolve("SHA256SUMS"), manifest)
        return directory to manifest
    }
}

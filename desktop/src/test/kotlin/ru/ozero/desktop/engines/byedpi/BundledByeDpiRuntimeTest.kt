package ru.ozero.desktop.engines.byedpi

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.Locale
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.settings.DesktopExecutableWorkspace

class BundledByeDpiRuntimeTest {
    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `unsupported platforms fail before reading any bundled data`() {
        val loader = object : ClassLoader(null) {
            override fun getResourceAsStream(name: String): InputStream = error("Unexpected read of $name")
        }
        for ((key, value) in listOf("os.name" to "Mac OS X", "os.arch" to "arm64")) {
            val original = System.setProperty(key, value)
            try {
                assertThrows(IllegalArgumentException::class.java) { BundledByeDpiRuntime(classLoader = loader) }
                assertFalse(BundledByeDpiRuntime.currentAvailability().runtimePlatformSupported)
            } finally {
                System.setProperty(key, original)
            }
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `Windows resources extract but full tunnel admission fails before process launch`() {
        val originalHost = System.setProperty("os.name", "Windows 11")
        val originalArch = System.setProperty("os.arch", "x86_64")
        try {
            val platform = TestPlatform(false, "windows-x86_64", "ciadpi.exe")
            val runtime = BundledByeDpiRuntime(classLoader = loader(platform, byteArrayOf(1), byteArrayOf(2)))
            runtime.use {
                assertEquals("ciadpi.exe", it.executable.fileName.toString())
                assertEquals(ByeDpiDesktopEngine.State.Stopped, it.state())
                val availability = it.availability()
                assertEquals(BundledByeDpiRuntime.currentAvailability(), availability)
                assertFalse(availability.availableForFullTunnel)
                val failure = assertThrows(IllegalStateException::class.java) { it.start("{}") }
                assertEquals(availability.reason, failure.message)
                assertEquals(ByeDpiDesktopEngine.State.Failed(availability.reason), it.state())
            }
            assertFalse(Files.exists(runtime.executable.parent))
        } finally {
            System.setProperty("os.name", originalHost)
            System.setProperty("os.arch", originalArch)
        }
    }

    @Test
    fun `invalid engine timeouts roll back a fully extracted runtime`() {
        val platform = currentPlatform()
        val before = runtimeWorkspaces()
        val resources = loader(platform, byteArrayOf(1), byteArrayOf(2))
        val failure = assertThrows(IllegalArgumentException::class.java) {
            BundledByeDpiRuntime(startupTimeoutMillis = 0, classLoader = resources)
        }
        assertEquals("Invalid ByeDPI startup timeout", failure.message)
        assertEquals(before, runtimeWorkspaces())
    }

    @Test
    fun `extracts runtime resources with private permissions and deletes them on close`() {
        val platform = currentPlatform()
        val executable = byteArrayOf(0x7f, 0x45, 0x4c, 0x46, 1, 2, 3)
        val license = "Bundled license fixture\n".toByteArray()
        val runtime = BundledByeDpiRuntime(classLoader = loader(platform, executable, license))
        val directory = runtime.executable.parent

        assertEquals(platform.executableName, runtime.executable.fileName.toString())
        assertEquals("LICENSE", runtime.licenseFile.fileName.toString())
        assertArrayEquals(executable, Files.readAllBytes(runtime.executable))
        assertArrayEquals(license, Files.readAllBytes(runtime.licenseFile))
        if (platform.linux) {
            assertEquals(privateDirectoryPermissions(), Files.getPosixFilePermissions(directory))
            assertEquals(privateExecutablePermissions(), Files.getPosixFilePermissions(runtime.executable))
            assertEquals(privateLicensePermissions(), Files.getPosixFilePermissions(runtime.licenseFile))
            assertTrue(Files.isExecutable(runtime.executable))
        }

        runtime.close()

        assertFalse(Files.exists(directory))
        runtime.close()
        assertThrows(IllegalStateException::class.java) { runtime.start("{}") }
    }

    @Test
    fun `missing license removes the partially extracted executable and workspace`() {
        val platform = currentPlatform()
        val before = runtimeWorkspaces()
        val executableResource = executableResource(platform)
        val loader = MemoryClassLoader(mapOf(executableResource to { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }))

        val failure = assertThrows(IllegalStateException::class.java) {
            BundledByeDpiRuntime(classLoader = loader)
        }

        assertEquals("Bundled ByeDPI resource is missing", failure.message)
        assertEquals(before, runtimeWorkspaces())
    }

    @Test
    fun `empty and oversized resources reject extraction and roll back the workspace`() {
        val platform = currentPlatform()
        val before = runtimeWorkspaces()
        val executableResource = executableResource(platform)
        val licenseResource = licenseResource(platform)
        val emptyLoader = MemoryClassLoader(
            mapOf(
                executableResource to { ByteArrayInputStream(ByteArray(0)) },
                licenseResource to { ByteArrayInputStream(byteArrayOf(1)) },
            ),
        )

        assertThrows(IllegalArgumentException::class.java) { BundledByeDpiRuntime(classLoader = emptyLoader) }
        assertEquals(before, runtimeWorkspaces())

        val oversizedExecutableLoader = MemoryClassLoader(
            mapOf(
                executableResource to { RepeatingInputStream(16L * 1024 * 1024 + 1) },
                licenseResource to { ByteArrayInputStream(byteArrayOf(1)) },
            ),
        )
        assertThrows(IllegalArgumentException::class.java) {
            BundledByeDpiRuntime(classLoader = oversizedExecutableLoader)
        }
        assertEquals(before, runtimeWorkspaces())

        val oversizedLicenseLoader = MemoryClassLoader(
            mapOf(
                executableResource to { ByteArrayInputStream(byteArrayOf(1)) },
                licenseResource to { RepeatingInputStream(1024L * 1024 + 1) },
            ),
        )
        assertThrows(IllegalArgumentException::class.java) {
            BundledByeDpiRuntime(classLoader = oversizedLicenseLoader)
        }
        assertEquals(before, runtimeWorkspaces())
    }

    private fun currentPlatform(): TestPlatform {
        val os = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
        val architecture = System.getProperty("os.arch").orEmpty().lowercase(Locale.ROOT)
        assumeTrue(os.contains("linux") || os.contains("windows"))
        assumeTrue(architecture in setOf("x86_64", "amd64"))
        val linux = os.contains("linux")
        return TestPlatform(
            linux = linux,
            resourceDirectory = if (linux) "linux-x86_64" else "windows-x86_64",
            executableName = if (linux) "ciadpi" else "ciadpi.exe",
        )
    }

    private fun loader(platform: TestPlatform, executable: ByteArray, license: ByteArray) = MemoryClassLoader(
        mapOf(
            executableResource(platform) to { ByteArrayInputStream(executable) },
            licenseResource(platform) to { ByteArrayInputStream(license) },
        ),
    )

    private fun executableResource(platform: TestPlatform) =
        "native/byedpi/${platform.resourceDirectory}/${platform.executableName}"

    private fun licenseResource(platform: TestPlatform) =
        "native/byedpi/${platform.resourceDirectory}/LICENSE"

    private fun runtimeWorkspaces(): Set<Path> {
        val tempDirectory = DesktopExecutableWorkspace.directory()
        if (!Files.isDirectory(tempDirectory)) return emptySet()
        Files.list(tempDirectory).use { paths ->
            return paths
                .filter { it.fileName.toString().startsWith("ozero-byedpi-runtime-") }
                .map(Path::toAbsolutePath)
                .toList()
                .toSet()
        }
    }

    private fun privateDirectoryPermissions() = setOf(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE,
    )

    private fun privateExecutablePermissions() = privateDirectoryPermissions()

    private fun privateLicensePermissions() = setOf(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
    )

    private data class TestPlatform(
        val linux: Boolean,
        val resourceDirectory: String,
        val executableName: String,
    )

    private class MemoryClassLoader(
        private val resources: Map<String, () -> InputStream>,
    ) : ClassLoader(null) {
        override fun getResourceAsStream(name: String): InputStream? = resources[name]?.invoke()
    }

    private class RepeatingInputStream(private var remaining: Long) : InputStream() {
        override fun read(): Int {
            if (remaining == 0L) return -1
            remaining--
            return 1
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (remaining == 0L) return -1
            val count = minOf(remaining, length.toLong()).toInt()
            buffer.fill(1, offset, offset + count)
            remaining -= count
            return count
        }
    }
}

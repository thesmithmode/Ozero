package ru.ozero.desktop.engines.singbox

import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

class SingboxPolicyTunRunnerBundledMatrixTest {
    @Test
    fun `missing bundled Wintun DLL and manifest are rejected`() = withTempDirectory { directory ->
        val missingDll = assertThrows(IOException::class.java) {
            SingboxPolicyTunRunner.copyWintunRuntime(directory.resolve("wintun.dll")) { null }
        }
        assertTrue(missingDll.message.orEmpty().contains("runtime is missing"))

        val missingManifest = assertThrows(IOException::class.java) {
            SingboxPolicyTunRunner.copyWintunRuntime(directory.resolve("wintun.dll")) { name ->
                if (name.endsWith("wintun.dll")) ByteArrayInputStream(byteArrayOf(1)) else null
            }
        }
        assertTrue(missingManifest.message.orEmpty().contains("manifest is missing"))
    }

    @Test
    fun `Wintun manifest validates size json pinned metadata and hash format`() = withTempDirectory { directory ->
        val dll = byteArrayOf(4, 5, 6)
        val wrongManifests = listOf(
            byteArrayOf(),
            ByteArray(32 * 1024 + 1) { ' '.code.toByte() },
            "{".toByteArray(),
            manifest(dll, runtime = "Other"),
            manifest(dll, target = "windows-arm64"),
            manifest(dll, version = "0.14.0"),
            manifest(dll, archiveHash = "0".repeat(64)),
            manifest(dll, hash = "bad-hash"),
        )

        wrongManifests.forEachIndexed { index, manifest ->
            assertThrows(Exception::class.java) {
                SingboxPolicyTunRunner.copyWintunRuntime(directory.resolve("wintun-$index.dll")) { name ->
                    resource(name, dll, manifest)
                }
            }
        }
    }

    @Test
    fun `Wintun copy rejects checksum mismatch and oversized runtime`() = withTempDirectory { directory ->
        val dll = byteArrayOf(8, 9)
        val mismatch = manifest(byteArrayOf(1, 2, 3))
        val hashFailure = assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunRunner.copyWintunRuntime(directory.resolve("mismatch.dll")) { name ->
                resource(name, dll, mismatch)
            }
        }
        assertTrue(hashFailure.message.orEmpty().contains("SHA-256"))

        val tooLarge = ByteArray(16 * 1024 * 1024 + 1)
        val sizeFailure = assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunRunner.copyWintunRuntime(directory.resolve("large.dll")) { name ->
                resource(name, tooLarge, manifest(tooLarge))
            }
        }
        assertTrue(sizeFailure.message.orEmpty().contains("invalid size"))

        val emptyFailure = assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunRunner.copyWintunRuntime(directory.resolve("empty.dll")) { name ->
                resource(name, byteArrayOf(), manifest(byteArrayOf()))
            }
        }
        assertTrue(emptyFailure.message.orEmpty().contains("invalid size"))
    }

    @Test
    fun `valid pinned Wintun is copied to destination`() = withTempDirectory { directory ->
        val dll = byteArrayOf(2, 4, 8, 16)
        val destination = directory.resolve("wintun.dll")

        SingboxPolicyTunRunner.copyWintunRuntime(destination) { name -> resource(name, dll, manifest(dll)) }

        assertArrayEquals(dll, Files.readAllBytes(destination))
    }

    @Test
    fun `bundled runtime extraction applies private executable permissions and cleanup`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        assumeTrue(System.getProperty("os.arch").lowercase() in setOf("amd64", "x86_64", "x64"))
        val runtime = withPlatform("Linux", "amd64") { BundledSingboxRuntime.extract() }
        try {
            assertTrue(Files.isRegularFile(runtime.executable))
            assertTrue(Files.isRegularFile(runtime.runtimeDirectory.resolve("libcronet.so")))
            assertEquals(
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
                Files.getPosixFilePermissions(runtime.executable),
            )
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(runtime.runtimeDirectory.resolve("libcronet.so")),
            )
        } finally {
            val directory = runtime.runtimeDirectory
            runtime.close()
            assertFalse(Files.exists(directory))
        }
    }

    @Test
    fun `unsupported platform closes extracted runtime`() = withRuntime { runtime, directory ->
        val failure = assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunRunner.extractBundled(
                runtimeExtractor = { runtime },
                operatingSystem = "Plan9",
                copyWintun = {},
                processFactory = { _, _ -> error("process factory must not be reached") },
            )
        }

        assertTrue(failure.message.orEmpty().contains("Windows and Linux"))
        assertFalse(Files.exists(directory))
    }

    @Test
    fun `Windows extraction leaves Wintun ownership to the privileged service`() = withRuntime {
            runtime,
            directory
        ->
        val copiedTo = mutableListOf<Path>()
        var selectedLinux: Boolean? = null
        val fakeProcess = stoppedProcess()
        val runner = SingboxPolicyTunRunner.extractBundled(
            runtimeExtractor = { runtime },
            operatingSystem = "Windows 11",
            copyWintun = { copiedTo.add(it) },
            processFactory = { linux, _ ->
                selectedLinux = linux
                fakeProcess
            },
        )

        assertTrue(copiedTo.isEmpty())
        assertEquals(false, selectedLinux)
        runner.close()
        assertFalse(Files.exists(directory))
    }

    @Test
    fun `Linux extraction skips Wintun copy and selects fake process`() = withRuntime { runtime, directory ->
        var selectedLinux: Boolean? = null
        val runner = SingboxPolicyTunRunner.extractBundled(
            runtimeExtractor = { runtime },
            operatingSystem = "Linux",
            copyWintun = { error("Linux must not copy Wintun") },
            processFactory = { linux, _ ->
                selectedLinux = linux
                stoppedProcess()
            },
        )

        assertEquals(true, selectedLinux)
        runner.close()
        assertFalse(Files.exists(directory))
    }

    @Test
    fun `Windows extraction does not copy a UI-owned Wintun runtime`() = withRuntime { runtime, directory ->
        assertThrows(IllegalStateException::class.java) {
            SingboxPolicyTunRunner.extractBundled(
                runtimeExtractor = { runtime },
                operatingSystem = "Windows",
                copyWintun = { error("Windows Wintun is owned by the service") },
                processFactory = { _, _ -> error("fake process construction failure") },
            )
        }
        assertFalse(Files.exists(directory))
    }

    @Test
    fun `runtime is closed when process construction fails`() = withRuntime { runtime, directory ->
        assertThrows(IllegalStateException::class.java) {
            SingboxPolicyTunRunner.extractBundled(
                runtimeExtractor = { runtime },
                operatingSystem = "Linux",
                copyWintun = {},
                processFactory = { _, _ -> error("fake process construction failure") },
            )
        }
        assertFalse(Files.exists(directory))
    }

    private fun resource(name: String, dll: ByteArray, manifest: ByteArray) = when {
        name.endsWith("wintun.dll") -> ByteArrayInputStream(dll)
        name.endsWith("source-manifest.json") -> ByteArrayInputStream(manifest)
        else -> null
    }

    private fun manifest(
        dll: ByteArray,
        runtime: String = "AmneziaWG",
        target: String = "windows-x86_64",
        version: String = "0.14.1",
        archiveHash: String = "07c256185d6ee3652e09fa55c0b673e2624b565e02c4b9091c79ca7d2f24ef51",
        hash: String = sha256(dll),
    ) = """
        {"runtime":"$runtime","target":"$target","wintun_version":"$version",
         "wintun_archive_sha256":"$archiveHash",
         "wintun_dll_sha256":"$hash"}
    """.trimIndent().toByteArray()

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun stoppedProcess() = object : PolicyTunProcess {
        override fun start(configJson: String, privateDataDirectory: Path) = PolicyTunProcess.State.Stopped
        override fun state() = PolicyTunProcess.State.Stopped
        override fun exitSignal() = null
        override fun stop() = PolicyTunProcess.State.Stopped
    }

    private fun withTempDirectory(block: (Path) -> Unit) {
        val directory = Files.createTempDirectory("wintun-matrix-")
        try {
            block(directory)
        } finally {
            Files.walk(directory).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }
    }

    private fun <T> withPlatform(os: String, architecture: String, block: () -> T): T {
        val previousOs = System.getProperty("os.name")
        val previousArchitecture = System.getProperty("os.arch")
        try {
            System.setProperty("os.name", os)
            System.setProperty("os.arch", architecture)
            return block()
        } finally {
            if (previousOs == null) System.clearProperty("os.name") else System.setProperty("os.name", previousOs)
            if (previousArchitecture == null) {
                System.clearProperty("os.arch")
            } else {
                System.setProperty("os.arch", previousArchitecture)
            }
        }
    }

    private fun withRuntime(block: (BundledSingboxRuntime, Path) -> Unit) {
        val directory = Files.createTempDirectory("singbox-runtime-matrix-")
        val runtime = BundledSingboxRuntime(directory.resolve("sing-box"), directory)
        try {
            block(runtime, directory)
        } finally {
            if (Files.exists(directory)) {
                Files.walk(directory).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
                }
            }
        }
    }
}

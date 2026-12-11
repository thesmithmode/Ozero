package ru.ozero.desktop.engines.byedpi

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class ByeDpiProcessLaunchersMatrixTest {
    @TempDir
    lateinit var temp: Path

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `JVM launcher preserves executable path working directory and argument boundaries`() {
        assumeSetprivAvailable()
        val executable = temp.resolve("fake ByeDPI launcher.sh")
        val capture = temp.resolve("captured args.txt")
        Files.writeString(
            executable,
            """#!/bin/sh
                |{
                |  printf 'cwd=%s\n' "${'$'}PWD"
                |  for arg do printf 'arg=%s\n' "${'$'}arg"; done
                |} > '${capture.toAbsolutePath()}'
                |printf 'fixture stdout\n'
                |printf 'fixture stderr\n' >&2
                |exit 0
            """.trimMargin(),
        )
        Files.setPosixFilePermissions(
            executable,
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE),
        )
        val extra = listOf("-s5", "value with spaces", "--literal=semi;colon", "-fexample.test")

        val process = JvmByeDpiProcessLauncher().start(executable, 19_876, extra)
        try {
            assertEquals(0, process.exitSignal.get(5, TimeUnit.SECONDS))
            process.drainOutputWithoutLogging()
            assertFalse(process.isAlive())
            assertEquals(
                listOf(
                    "cwd=${temp.toAbsolutePath()}",
                    "arg=--ip", "arg=127.0.0.1", "arg=--port", "arg=19876", "arg=-N",
                    "arg=-s5", "arg=value with spaces", "arg=--literal=semi;colon", "arg=-fexample.test",
                ),
                Files.readAllLines(capture),
            )
        } finally {
            process.terminate(1_000)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `JVM launcher termination cleans up a long running executable`() {
        assumeSetprivAvailable()
        val executable = temp.resolve("fake-long-running.sh")
        Files.writeString(executable, "#!/bin/sh\nexec /bin/sleep 30\n")
        Files.setPosixFilePermissions(
            executable,
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE),
        )

        val process = JvmByeDpiProcessLauncher().start(executable, 1080, emptyList())

        assertTrue(process.isAlive())
        assertTrue(process.terminate(2_000))
        assertFalse(process.isAlive())
        assertTrue(process.exitSignal.get(5, TimeUnit.SECONDS) != 0)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `JVM launcher reports process creation errors without a managed process`() {
        assumeSetprivAvailable()
        val missing = temp.resolve("missing directory").resolve("missing executable")

        assertThrows(IOException::class.java) {
            JvmByeDpiProcessLauncher().start(missing, 1080, listOf("-s5"))
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `Linux launcher rejects invalid ports before inspecting bundled files or contacting helper`() {
        val launcher = LinuxByeDpiProcessLauncher()
        val missing = temp.resolve("does-not-exist")

        listOf(1023, 0, -1, 65_536).forEach { port ->
            assertThrows(IllegalArgumentException::class.java) {
                launcher.start(missing, port, listOf("-s5"))
            }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `Linux helper request retains argument boundaries and pins runtime identity`() {
        val arguments = listOf("-s5", "value with spaces", "--literal=semi;colon", "-fexample.test")

        val request = serializeLinuxRequest(32_768, arguments)

        assertEquals(1, request.getInt("version"))
        assertEquals("byedpi", request.getString("mode"))
        assertEquals("0.17.3", request.getString("runtimeVersion"))
        assertEquals("7efde1b1296eaaa187b70e951894dde17527489c", request.getString("sourceCommit"))
        assertEquals(
            "1a9c8e1ca332c086e0e6ac84c956881678611f96f66fff53430f6bcabb7e6ef7",
            request.getString("patchSha256"),
        )
        assertEquals(438, request.getInt("socketMark"))
        assertEquals(32_768, request.getInt("listenPort"))
        assertEquals(
            arguments,
            request.getJSONArray("arguments").let { array ->
                (0 until array.length()).map(array::getString)
            },
        )
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `Linux launcher rejects missing directory and symlink executable paths before starting helper`() {
        val launcher = LinuxByeDpiProcessLauncher()
        val directory = Files.createDirectory(temp.resolve("executable-directory"))
        val binary = Files.write(temp.resolve("fixture-binary"), byteArrayOf(1, 2, 3, 4))
        val symlink = temp.resolve("fixture-symlink")
        Files.createSymbolicLink(symlink, binary.fileName)

        val missingFailure = assertThrows(IllegalArgumentException::class.java) {
            launcher.start(temp.resolve("missing-binary"), 1080, emptyList())
        }
        val directoryFailure = assertThrows(IllegalArgumentException::class.java) {
            launcher.start(directory, 1080, emptyList())
        }
        val symlinkFailure = assertThrows(IllegalArgumentException::class.java) {
            launcher.start(symlink, 1080, emptyList())
        }

        assertEquals("Bundled ByeDPI executable is unavailable", missingFailure.message)
        assertEquals("Bundled ByeDPI executable is unavailable", directoryFailure.message)
        assertEquals("Bundled ByeDPI executable is unavailable", symlinkFailure.message)
        assertTrue(Files.isRegularFile(binary))
    }

    private fun serializeLinuxRequest(port: Int, arguments: List<String>): JSONObject {
        val companion = LinuxByeDpiProcessLauncher::class.java.declaredFields
            .single { it.name == "Companion" }
            .apply { isAccessible = true }
            .get(null)
        val method = companion.javaClass.declaredMethods.single { it.name == "serializeRequest" }
        method.isAccessible = true
        return JSONObject(method.invoke(companion, port, arguments) as String)
    }

    private fun assumeSetprivAvailable() {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/setpriv")), "setpriv is required by parent-bound launch")
    }
}

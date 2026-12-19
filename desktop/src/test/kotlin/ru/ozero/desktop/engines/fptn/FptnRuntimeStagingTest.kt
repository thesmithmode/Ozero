package ru.ozero.desktop.engines.fptn

import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.vpn.routing.PlatformRouteConfigurator

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class FptnRuntimeStagingTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `native search path prepends workspace without introducing an empty directory`() {
        val env = mutableMapOf("PATH" to "system;tools")
        prependFptnRuntimePath(env, root, windows = false)
        assertEquals(mapOf("PATH" to "system;tools", "LD_LIBRARY_PATH" to root.toString()), env)
        prependFptnRuntimePath(env, root, windows = true)
        assertEquals("$root;system;tools", env["PATH"])

        env["PATH"] = ""
        env["LD_LIBRARY_PATH"] = "/lib:/usr/lib"
        prependFptnRuntimePath(env, root, windows = true)
        prependFptnRuntimePath(env, root, windows = false)
        assertEquals(mapOf("PATH" to root.toString(), "LD_LIBRARY_PATH" to "$root:/lib:/usr/lib"), env)
    }

    @Test
    fun `Windows staging requires the client library and Wintun beside the host`() {
        val files = listOf("fptn-desktop-host.exe", "fptn_desktop_host.dll", "wintun.dll")
        val workspace = Files.createDirectory(root.resolve("complete"))
        val executable = stage("Windows 11", "amd64", workspace, "windows-x86_64", files)
        assertEquals(workspace.resolve(files.first()), executable)
        files.forEach { assertEquals("fixture:$it", Files.readString(workspace.resolve(it))) }

        for (missing in files) {
            val partial = Files.createDirectory(root.resolve("without-$missing"))
            val failure = assertThrows(IllegalStateException::class.java) {
                stage("Windows 11", "x64", partial, "windows-x86_64", files - missing)
            }
            assertEquals("FPTN desktop runtime resource is missing", failure.message)
            assertFalse(Files.exists(partial.resolve(missing)))
        }
    }

    @Test
    fun `Linux staging grants execution to the runner owner only`() {
        assumeTrue(Files.getFileStore(root).supportsFileAttributeView("posix"))
        val files = listOf("fptn-desktop-host", "libfptn_desktop_host.so")
        val runner = stage("Linux", "x86_64", root, "linux-x86_64", files)
        assertEquals(root.resolve(files.first()), runner)
        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE),
            Files.getPosixFilePermissions(runner),
        )
        assertEquals("fixture:${files.last()}", Files.readString(root.resolve(files.last())))
        assertFalse(Files.isExecutable(root.resolve(files.last())))
    }

    @Test
    fun `unsupported OS or CPU is rejected before resource lookup`() {
        for ((os, arch, reason) in listOf(
            Triple("Linux", "aarch64", "FPTN desktop runtime supports x64 only"),
            Triple("Other", "amd64", "FPTN desktop runtime supports Windows and Linux only"),
        )) {
            val failure = assertThrows(IllegalArgumentException::class.java) {
                stage(os, arch, root, "", emptyList())
            }
            assertEquals(reason, failure.message)
            Files.list(root).use { assertEquals(0L, it.count()) }
        }
    }

    // Load the unmodified connection class with inert resources, independent of the installed native bundle.
    private fun stage(os: String, arch: String, workspace: Path, platform: String, files: List<String>): Path {
        val type = FptnDesktopConnection::class.java
        val resources = files.associateBy { "native/fptn/$platform/$it" }
        val loader = object : URLClassLoader(arrayOf(type.protectionDomain.codeSource.location), type.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name != type.name && !name.startsWith(type.name + "$")) return super.loadClass(name, resolve)
                return (findLoadedClass(name) ?: findClass(name)).also { if (resolve) resolveClass(it) }
            }

            override fun getResourceAsStream(name: String): InputStream? =
                if (name.startsWith("native/fptn/")) {
                    resources[name]?.let { "fixture:$it".byteInputStream() }
                } else {
                    super.getResourceAsStream(name)
                }
        }
        loader.use {
            val isolated = it.loadClass(type.name)
            val stage = isolated.getDeclaredMethod("stageRuntime", Path::class.java).apply { isAccessible = true }
            val connection = isolated.getConstructor(
                PlatformRouteConfigurator::class.java,
                Function0::class.java,
                Function1::class.java,
                Function1::class.java,
            ).newInstance(
                PlatformRouteConfigurator(),
                { false },
                { _: String -> "192.0.2.1" },
                null,
            ) as AutoCloseable
            connection.use {
                val previousOS = System.setProperty("os.name", os)
                val previousArch = System.setProperty("os.arch", arch)
                try {
                    return stage.invoke(connection, workspace) as Path
                } catch (failure: InvocationTargetException) {
                    throw failure.targetException
                } finally {
                    System.setProperty("os.arch", previousArch)
                    System.setProperty("os.name", previousOS)
                }
            }
        }
    }
}

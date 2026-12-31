package ru.ozero.desktop.engines.singbox

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopExecutableWorkspace
import ru.ozero.desktop.settings.parentBoundCommand
import ru.ozero.singboxfmt.LocalProxyBean
import ru.ozero.singboxconfig.PsiphonAdapterContract
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DesktopPsiphonAdapterTest {
    @Test
    fun followsTheSharedReadinessAndFailureContract() = runBlocking {
        requireSupportedPlatform()
        PsiphonAdapterContract.check { child ->
            DesktopPsiphonSession(
                resource = { ByteArrayInputStream(byteArrayOf(1)) },
                launch = { child },
                verify = { it == 1080 },
            )
        }
    }

    @Test
    fun stagesAndOwnsThePlatformProcess() = runBlocking {
        requireSupportedPlatform()
        val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
        val target = if (windows) "windows-x86_64" else "linux-x86_64"
        val executableName = if (windows) "ozero-psiphon.exe" else "ozero-psiphon"
        val contents = byteArrayOf(1, 2, 3)
        val child = Child()
        var resource = ""
        var builder: ProcessBuilder? = null
        val session = DesktopPsiphonSession(
            resource = { path ->
                resource = path
                ByteArrayInputStream(contents)
            },
            launch = { process ->
                builder = process
                child
            },
            verify = { it == 1080 },
        )
        val bean = bean()
        try {
            assertEquals(12345, session.start(bean))
            val actual = assertNotNull(builder)
            val directory = actual.directory()
            val executable = directory.resolve(executableName)
            assertEquals("native/psiphon/$target/$executableName", resource)
            assertEquals(DesktopExecutableWorkspace.directory().toRealPath(), directory.toPath().parent.toRealPath())
            assertTrue(directory.name.startsWith("ozero-psiphon-"))
            assertContentEquals(contents, executable.readBytes())
            assertEquals(parentBoundCommand(listOf(executable.absolutePath)), actual.command())
            assertEquals(ProcessBuilder.Redirect.DISCARD, actual.redirectError())
            if (!windows) {
                assertTrue(executable.canExecute())
                val permissions = Files.getPosixFilePermissions(directory.toPath())
                assertEquals(PosixFilePermissions.fromString("rwx------"), permissions)
            }
            assertTrue(child.received.toString("UTF-8").contains(bean.targetServerEntry))
            assertTrue(session.isReady())
            assertTrue(session.verifyRoute(1080))
            assertFalse(session.verifyRoute(1081))
            session.stop()
            assertFalse(child.running)
            assertFalse(directory.exists())
            assertEquals(0, session.port)
        } finally {
            session.stop()
        }
    }

    @Test
    fun clearsProxyEnvironmentBeforeLaunch() = runBlocking {
        requireSupportedPlatform()
        var builder: ProcessBuilder? = null
        val session = DesktopPsiphonSession(
            resource = { ByteArrayInputStream(byteArrayOf(1)) },
            processBuilder = { command ->
                ProcessBuilder(command).apply {
                    environment()["OZERO_FAKE_PROXY"] = "fixture"
                    environment()["ozero_other_proxy"] = "fixture"
                    environment()["OZERO_KEEP"] = "fixture"
                }
            },
            launch = { process ->
                builder = process
                Child()
            },
            verify = { false },
        )
        try {
            session.start(bean())
            val environment = assertNotNull(builder).environment()
            assertFalse(environment.containsKey("OZERO_FAKE_PROXY"))
            assertFalse(environment.containsKey("ozero_other_proxy"))
            assertEquals("fixture", environment["OZERO_KEEP"])
        } finally {
            session.stop()
        }
    }

    @Test
    fun cleansWorkspaceAfterLaunchFailure() = runBlocking {
        requireSupportedPlatform()
        var builder: ProcessBuilder? = null
        val session = DesktopPsiphonSession(
            resource = { ByteArrayInputStream(byteArrayOf(1)) },
            launch = { process ->
                builder = process
                throw IOException("fixture")
            },
            verify = { false },
        )
        assertFailsWith<IOException> { session.start(bean()) }
        assertFalse(assertNotNull(builder).directory().exists())
        assertEquals(0, session.port)
    }

    @Test
    fun rejectsMissingResourceWithoutLaunching() = runBlocking {
        requireSupportedPlatform()
        val session = DesktopPsiphonSession(
            resource = { null },
            launch = { error("unexpected launch") },
            verify = { false },
        )
        assertFailsWith<IllegalStateException> { session.start(bean()) }
        assertFalse(session.isReady())
    }

    private fun bean() = LocalProxyBean().apply {
        protocol = "psiphon"
        propagationChannelId = "channel"
        sponsorId = "sponsor"
        targetServerEntry = "ab".repeat(16)
    }

    private fun requireSupportedPlatform() {
        val os = System.getProperty("os.name")
        val arch = System.getProperty("os.arch")
        val supportedOs = os.startsWith("Windows", ignoreCase = true) || os.startsWith("Linux", ignoreCase = true)
        val supportedArch = arch.equals("amd64", ignoreCase = true) || arch.equals("x86_64", ignoreCase = true)
        assumeTrue(supportedOs && supportedArch)
    }

    private class Child : Process() {
        val received = ByteArrayOutputStream()
        private val notices = ByteArrayInputStream("PSIPHON 12345\n".toByteArray())

        @Volatile
        var running = true
        override fun getOutputStream() = received
        override fun getInputStream() = notices
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor() = exitValue()
        override fun exitValue(): Int = if (running) throw IllegalThreadStateException() else 0
        override fun destroy() {
            running = false
        }
    }
}

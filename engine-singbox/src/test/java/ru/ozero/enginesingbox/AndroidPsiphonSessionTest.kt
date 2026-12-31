package ru.ozero.enginesingbox

import android.content.Context
import android.content.pm.ApplicationInfo
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.singboxfmt.LocalProxyBean
import ru.ozero.singboxconfig.PsiphonAdapterContract

class AndroidPsiphonSessionTest {
    @TempDir
    lateinit var root: File

    private fun session(cache: File = root): AndroidPsiphonSession {
        val context = mockk<Context>()
        val applicationInfo = mockk<ApplicationInfo>()
        every { context.applicationInfo } returns applicationInfo
        applicationInfo.nativeLibraryDir = root.absolutePath
        every { context.cacheDir } returns cache
        return AndroidPsiphonSession(context)
    }

    private fun profile() = LocalProxyBean().apply {
        protocol = "psiphon"
        propagationChannelId = "test"
        sponsorId = "owner"
        targetServerEntry = "ab".repeat(16)
    }

    @Test
    fun followsTheSharedReadinessAndFailureContract() = runBlocking {
        val executable = root.resolve("libozero_psiphon.so")
        executable.writeText("fixture")
        assertTrue(executable.setExecutable(true))
        val context = mockk<Context>()
        val info = mockk<ApplicationInfo>()
        every { context.applicationInfo } returns info
        info.nativeLibraryDir = root.absolutePath
        every { context.cacheDir } returns root
        PsiphonAdapterContract.check { child ->
            AndroidPsiphonSession(context, launch = { builder ->
                assertEquals(listOf(executable.absolutePath), builder.command())
                child
            }, verify = { it == 1080 })
        }
    }

    @Test
    fun missingOrNonExecutableBinaryFailsWithoutCreatingAWorkspace() = runBlocking {
        val engine = session()
        val missing = assertFailsWith<IllegalStateException> { engine.start(profile()) }
        assertEquals("Psiphon is unavailable on this device", missing.message)
        val executable = root.resolve("libozero_psiphon.so")
        executable.writeText("unused")
        assertTrue(executable.setExecutable(false, false))
        val inaccessible = assertFailsWith<IllegalStateException> { engine.start(profile()) }
        assertEquals("Psiphon is unavailable on this device", inaccessible.message)
        assertEquals(listOf(executable.name), root.list().orEmpty().toList())
        assertFalse(engine.isReady())
    }

    @Test
    fun unavailableCacheDoesNotStartTheBundledBinary() = runBlocking {
        val executable = root.resolve("libozero_psiphon.so")
        executable.writeText("#!/bin/sh\ntouch should-not-run\n")
        assertTrue(executable.setExecutable(true))
        val engine = session(root.resolve("missing-cache"))
        assertFailsWith<IOException> { engine.start(profile()) }
        assertFalse(engine.isReady())
        assertEquals(listOf(executable.name), root.list().orEmpty().toList())
    }

    @Test
    fun routeVerificationUsesTheBridgePortAndAcceptsZeroLatencyOnlyAfterStartup() = runBlocking {
        val executable = root.resolve("libozero_psiphon.so")
        executable.writeText("#!/bin/sh\nIFS= read -r config\nprintf 'PSIPHON 32123\\n'\nexec cat >/dev/null\n")
        assertTrue(executable.setExecutable(true))
        val engine = session()
        mockkConstructor(SingboxHttp204RoutedProbe::class)
        try {
            coEvery { anyConstructed<SingboxHttp204RoutedProbe>().probeLatencyMs(any()) } returns -1L andThen 0L
            assertFalse(engine.verifyRoute(14000))
            assertEquals(32123, engine.start(profile()))
            assertFalse(engine.verifyRoute(14000))
            assertTrue(engine.verifyRoute(14000))
            engine.stop()
            assertFalse(engine.verifyRoute(14000))
            coVerify(exactly = 2) { anyConstructed<SingboxHttp204RoutedProbe>().probeLatencyMs(14000) }
        } finally {
            unmockkConstructor(SingboxHttp204RoutedProbe::class)
            engine.stop()
        }
    }

    @Test
    fun startsBundledExecutableInPrivateWorkspaceAndRemovesItOnStop() = runBlocking {
        val executable = root.resolve("libozero_psiphon.so")
        executable.writeText(
            "#!/bin/sh\nIFS= read -r config\nprintf '%s' \"\$config\" > received.json\n" +
                "printf 'PSIPHON 32123\\n'\nexec cat >/dev/null\n",
        )
        assertTrue(executable.setExecutable(true))
        val engine = session()
        try {
            assertEquals(32123, engine.start(profile()))
            assertTrue(engine.isReady())
            val workspace = root.listFiles().orEmpty().single { it.isDirectory }
            assertTrue(workspace.name.startsWith("psiphon-"))
            assertTrue(workspace.resolve("received.json").readText().contains("\"SponsorId\":\"owner\""))
        } finally {
            engine.stop()
        }
        assertFalse(engine.isReady())
        assertEquals(listOf(executable.name), root.list().orEmpty().toList())
    }
}

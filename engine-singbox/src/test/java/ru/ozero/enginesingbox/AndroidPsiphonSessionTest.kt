package ru.ozero.enginesingbox

import android.content.Context
import android.content.pm.ApplicationInfo
import io.mockk.every
import io.mockk.mockk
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

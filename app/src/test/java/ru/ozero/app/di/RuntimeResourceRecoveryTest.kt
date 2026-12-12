package ru.ozero.app.di

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.app.relay.AndroidDummyPipeFactory
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RuntimeResourceRecoveryTest {
    @TempDir lateinit var root: File

    @Test
    fun masqueStartupRemovesAbandonedSessionsAndKeepsOtherStateWithoutLaunchingBinary() = runBlocking {
        val context = mockk<Context>()
        every { context.noBackupFilesDir } returns root
        every { context.applicationInfo } returns ApplicationInfo().apply { nativeLibraryDir = root.absolutePath }
        val directory = root.resolve("masque-runtime")
        val stale = directory.resolve("masque-previous")
        assertTrue(stale.mkdirs())
        stale.resolve("leftover").writeText("temporary")
        val unrelated = directory.resolve("other")
        unrelated.writeText("retained")
        val runtime = MasqueModule.provideMasqueRuntime(context)
        assertFalse(stale.exists())
        assertEquals("retained", unrelated.readText())
        val prefs = mockk<DataStore<Preferences>> { every { data } returns flowOf(preferencesOf()) }
        val store = MasqueModule.provideMasqueStore(prefs)
        val engine = MasqueModule.provideMasqueEngine(context, runtime, store)
        assertEquals(EngineId.MASQUE, engine.id)
        assertNull(engine.buildManualConfigAwaitingStorage(SettingsModel(manualEngine = EngineId.MASQUE)))
        assertNull(MasqueModule.provideMasqueRuntimeConfigProvider(store).changes.first())
    }

    @Test
    fun pipeTransfersReaderOwnershipOnlyAfterFlagSetupAndLeavesWriterToCaller() {
        checkPipe(failFlags = false)
    }

    @Test
    fun unsupportedNonBlockingFlagDoesNotDiscardEitherPipeEndpoint() {
        checkPipe(failFlags = true)
    }

    private fun checkPipe(failFlags: Boolean) {
        val reader = mockk<ParcelFileDescriptor>()
        val writer = mockk<ParcelFileDescriptor>()
        val descriptor = FileDescriptor()
        every { reader.fileDescriptor } returns descriptor
        every { reader.detachFd() } returns 26
        justRun { writer.close() }
        mockkStatic(ParcelFileDescriptor::class, Os::class) {
            every { ParcelFileDescriptor.createPipe() } returns arrayOf(reader, writer)
            if (failFlags) {
                every { Os.fcntlInt(descriptor, any(), any()) } throws IOException("not supported")
            } else {
                every { Os.fcntlInt(descriptor, any(), any()) } returns 8
            }
            val handle = AndroidDummyPipeFactory.create()
            assertEquals(26, handle.readFd)
            assertSame(writer, handle.writeEnd)
            verifyOrder {
                Os.fcntlInt(descriptor, any(), 0)
                reader.detachFd()
            }
            verify(exactly = if (failFlags) 1 else 2) { Os.fcntlInt(descriptor, any(), any()) }
            verify(exactly = 0) { writer.close() }
            handle.writeEnd.close()
            verify(exactly = 1) { writer.close() }
        }
    }
}

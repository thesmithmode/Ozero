package ru.ozero.enginefptn

import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.test.assertFailsWith

class AndroidFptnTunIoTest {
    @Test
    fun `duplicates adopted tun fd before transferring caller ownership`() = withDescriptors { file, source, copy ->
        val streams = androidTunIo().open(TUN_FD)
        try {
            assertNotNull(streams.pfd)
            assertSame(enginePfd, streams.pfd)
            assertTrue(source.fd.valid())
            assertTrue(copy.fd.valid())

            streams.completeAttach()
            assertFalse(source.fd.valid())
            streams.output.write(0x5a)
            streams.output.flush()

            assertEquals(1L, file.length())
            assertEquals(0x5a, file.readBytes().single().toInt())
            verify(exactly = 1) { callerPfd.close() }
            verify(exactly = 0) { callerPfd.detachFd() }
        } finally {
            streams.close()
        }
        assertFalse(copy.fd.valid())
        verify(exactly = 1) { enginePfd.close() }
    }

    @Test
    fun `abort detaches caller and closes only the engine descriptor`() = withDescriptors { _, source, copy ->
        val streams = androidTunIo().open(TUN_FD)
        try {
            streams.abortAttach()
        } finally {
            streams.close()
        }

        assertTrue(source.fd.valid())
        assertFalse(copy.fd.valid())
        verify(exactly = 1) { callerPfd.detachFd() }
        verify(exactly = 0) { callerPfd.close() }
        verify(exactly = 1) { enginePfd.close() }
    }

    @Test
    fun `duplication failure returns caller ownership and preserves original error`() = withDescriptors { _, source, _ ->
        val failure = IOException("dup")
        every { ParcelFileDescriptor.dup(source.fd) } throws failure

        assertSame(failure, assertFailsWith<IOException> { androidTunIo().open(TUN_FD) })

        assertTrue(source.fd.valid())
        verify(exactly = 1) { callerPfd.detachFd() }
        verify(exactly = 0) { callerPfd.close() }
        verify(exactly = 0) { enginePfd.close() }
    }

    private val callerPfd = mockk<ParcelFileDescriptor>()
    private val enginePfd = mockk<ParcelFileDescriptor>()

    private fun withDescriptors(test: (File, RandomAccessFile, RandomAccessFile) -> Unit) {
        val file = File.createTempFile("fptn-tun-", ".fd")
        mockkStatic(ParcelFileDescriptor::class)
        try {
            RandomAccessFile(file, "rw").use { source ->
                RandomAccessFile(file, "rw").use { copy ->
                    every { ParcelFileDescriptor.adoptFd(TUN_FD) } returns callerPfd
                    every { callerPfd.fileDescriptor } returns source.fd
                    every { callerPfd.close() } answers { source.close() }
                    every { callerPfd.detachFd() } returns TUN_FD
                    every { ParcelFileDescriptor.dup(source.fd) } returns enginePfd
                    every { enginePfd.fileDescriptor } returns copy.fd
                    every { enginePfd.close() } answers { copy.close() }
                    test(file, source, copy)
                }
            }
        } finally {
            unmockkStatic(ParcelFileDescriptor::class)
            file.delete()
        }
    }

    private fun androidTunIo(): FptnTunIo {
        val type = Class.forName("ru.ozero.enginefptn.AndroidFptnTunIo")
        val instance = type.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
        return instance as FptnTunIo
    }

    private companion object {
        const val TUN_FD = 41
    }
}

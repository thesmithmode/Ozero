package ru.ozero.enginefptn

import android.os.ParcelFileDescriptor
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AndroidFptnTunIoTest {
    @Test
    fun `duplicates adopted tun fd before transferring caller ownership`() {
        val file = File.createTempFile("fptn-tun-", ".fd")
        val callerPfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE)
        val tunFd = callerPfd.detachFd()
        val streams = androidTunIo().open(tunFd)

        try {
            assertNotNull(streams.pfd)

            streams.completeAttach()
            streams.output.write(0x5a)
            streams.output.flush()

            assertEquals(1L, file.length())
        } finally {
            streams.close()
            file.delete()
        }
    }

    private fun androidTunIo(): FptnTunIo {
        val type = Class.forName("ru.ozero.enginefptn.AndroidFptnTunIo")
        val instance = type.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
        return instance as FptnTunIo
    }
}

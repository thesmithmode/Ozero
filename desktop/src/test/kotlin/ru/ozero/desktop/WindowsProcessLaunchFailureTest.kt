package ru.ozero.desktop

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WindowsProcessLaunchFailureTest {
    @Test
    fun `extracts CreateProcess error code without localized suffix`() {
        val failure = IOException(
            "Could not start Windows PowerShell",
            IOException("CreateProcess error=5, Access is denied: C:\\private\\path\\powershell.exe"),
        )

        assertEquals("createprocess-error-5", windowsProcessLaunchFailureCode(failure))
    }

    @Test
    fun `extracts CreatePipe code from fixed fallback format`() {
        assertEquals(
            "createpipe-error-2",
            windowsProcessLaunchFailureCode(IOException("CreatePipe failed, error=2")),
        )
    }

    @Test
    fun `unknown and out of range messages produce fixed fallback`() {
        assertEquals("unknown", windowsProcessLaunchFailureCode(IOException("access denied C:\\secret")))
        assertEquals(
            "unknown",
            windowsProcessLaunchFailureCode(IOException("CreateProcess error=4294967296, private suffix")),
        )
    }

    @Test
    fun `ignores unanchored and non IOException messages`() {
        assertEquals("unknown", windowsProcessLaunchFailureCode(IOException("prefix CreateProcess error=5, text")))
        val failure = IOException("wrapper", IllegalStateException("CreateProcess error=5, text"))

        assertEquals("unknown", windowsProcessLaunchFailureCode(failure))
    }

    @Test
    fun `accepts the largest unsigned Win32 error and checks nested causes within the depth bound`() {
        var failure: IOException = IOException("CreateProcess error=4294967295, native failure")
        repeat(7) { failure = IOException("wrapper", failure) }

        assertEquals("createprocess-error-4294967295", windowsProcessLaunchFailureCode(failure))

        failure = IOException("wrapper", failure)
        assertEquals("unknown", windowsProcessLaunchFailureCode(failure))
    }

    @Test
    fun `cause cycles return the fixed unknown code`() {
        val failure = CyclicIOException()
        failure.next = failure

        assertEquals("unknown", windowsProcessLaunchFailureCode(failure))
    }

    @Test
    fun `process and pipe fallback patterns require valid unsigned decimal error values`() {
        assertEquals(
            "createprocess-error-0",
            windowsProcessLaunchFailureCode(IOException("CreateProcess failed, error=0")),
        )
        assertEquals(
            "createpipe-error-4294967295",
            windowsProcessLaunchFailureCode(IOException("CreatePipe error=4294967295, native failure")),
        )
        assertEquals("unknown", windowsProcessLaunchFailureCode(IOException("CreatePipe error=-1, native failure")))
        assertEquals("unknown", windowsProcessLaunchFailureCode(IOException("CreateProcess error=, native failure")))
    }

    @Test
    fun `process and pipe failure formats normalize case and leading zeroes`() {
        assertEquals(
            "createprocess-error-5",
            windowsProcessLaunchFailureCode(IOException("CreateProcess error=0000000005, native failure")),
        )
        assertEquals(
            "createpipe-error-13",
            windowsProcessLaunchFailureCode(IOException("CreatePipe error=13, native failure")),
        )
        assertEquals(
            "createprocess-error-87",
            windowsProcessLaunchFailureCode(IOException("CreateProcess failed, error=87")),
        )
        assertEquals(
            "createpipe-error-87",
            windowsProcessLaunchFailureCode(IOException("CreatePipe failed, error=87")),
        )
        assertEquals(
            "unknown",
            windowsProcessLaunchFailureCode(IOException("CreatePipe failed, error=4294967296")),
        )
    }

    private class CyclicIOException : IOException() {
        var next: Throwable? = null

        override val cause: Throwable?
            get() = next
    }
}

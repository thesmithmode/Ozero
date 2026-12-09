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
}

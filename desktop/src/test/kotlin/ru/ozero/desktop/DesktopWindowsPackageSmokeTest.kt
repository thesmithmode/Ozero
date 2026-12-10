package ru.ozero.desktop

import java.io.InputStream
import java.net.SocketTimeoutException
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DesktopWindowsPackageSmokeTest {
    @Test
    fun `HTTP smoke accepts a complete framed marker without waiting for socket closure`() {
        val response = "HTTP/1.1 200 OK\r\nContent-Length: 6\r\n\r\nmarker".toByteArray()
        val input = object : InputStream() {
            private var offset = 0

            override fun read(): Int {
                if (offset >= response.size) throw SocketTimeoutException("The peer has not closed")
                return response[offset++].toInt() and 0xff
            }
        }

        assertEquals("marker", readInstalledHttpMarker(input))
    }

    @Test
    fun `HTTP smoke rejects missing duplicate oversized and truncated response framing`() {
        val invalidResponses = listOf(
            "HTTP/1.1 200 OK\r\n\r\nmarker",
            "HTTP/1.1 200 OK\r\nContent-Length: 6\r\nContent-Length: 6\r\n\r\nmarker",
            "HTTP/1.1 200 OK\r\nContent-Length: 16385\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 6\r\n\r\nmark",
        )

        invalidResponses.forEach { response ->
            assertThrows(IllegalStateException::class.java) {
                readInstalledHttpMarker(response.byteInputStream())
            }
        }
    }

    @Test
    fun `package smoke refuses to run outside Windows before entering installed checks`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        val reportedStages = mutableListOf<String>()

        val failure = assertThrows(IllegalStateException::class.java) {
            DesktopWindowsPackageSmoke.run { stage -> reportedStages.add(stage) }
        }

        assertEquals("Windows package smoke is available only on Windows", failure.message)
        assertEquals(emptyList<String>(), reportedStages)
    }
}

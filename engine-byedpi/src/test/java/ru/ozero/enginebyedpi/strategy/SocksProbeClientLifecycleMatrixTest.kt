package ru.ozero.enginebyedpi.strategy

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URL

class SocksProbeClientLifecycleMatrixTest {
    @Test
    fun `probe applies bounded timeouts and disconnects after successful read`() = runTest {
        val connection = mockk<HttpURLConnection>(relaxed = true)
        every { connection.responseCode } returns 200
        every { connection.contentLengthLong } returns 1L
        every { connection.inputStream } returns "x".byteInputStream()
        var captured: URL? = null
        var proxy: Proxy? = null
        val probe = HttpSocksProbeClient(
            proxyPort = 12345,
            timeoutMs = 321,
            urlOpener = { url, selectedProxy ->
                captured = url
                proxy = selectedProxy
                connection
            },
        )

        val result = probe.probe("https://example.test/path")

        assertTrue(result.success)
        assertEquals("https://example.test/path", captured.toString())
        assertEquals(Proxy.Type.SOCKS, proxy?.type())
        verify(exactly = 1) { connection.setConnectTimeout(321) }
        verify(exactly = 1) { connection.setReadTimeout(321) }
        verify(exactly = 1) { connection.disconnect() }
    }

    @Test
    fun `response timeout is returned as failure and still disconnects`() = runTest {
        val connection = mockk<HttpURLConnection>(relaxed = true)
        every { connection.responseCode } throws SocketTimeoutException("private endpoint detail")
        val result = HttpSocksProbeClient(
            proxyPort = 1080,
            urlOpener = { _, _ -> connection },
        ).probe("timeout.test")

        assertFalse(result.success)
        assertEquals("SocketTimeoutException", result.error)
        assertEquals(-1, result.responseCode)
        verify(exactly = 1) { connection.disconnect() }
    }

    @Test
    fun `disconnect exception does not replace probe result`() = runTest {
        val connection = mockk<HttpURLConnection>(relaxed = true)
        every { connection.responseCode } returns 204
        every { connection.contentLengthLong } returns 0L
        every { connection.inputStream } returns ByteArrayInputStream(byteArrayOf())
        every { connection.disconnect() } throws IllegalStateException("already closed")

        val result = HttpSocksProbeClient(
            proxyPort = 1080,
            urlOpener = { _, _ -> connection },
        ).probe("healthy.test")

        assertTrue(result.success)
        assertEquals(204, result.responseCode)
    }
}

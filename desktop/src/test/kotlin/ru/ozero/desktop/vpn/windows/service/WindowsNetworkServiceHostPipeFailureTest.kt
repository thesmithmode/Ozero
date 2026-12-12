package ru.ozero.desktop.vpn.windows.service

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.nio.ByteBuffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsNetworkServiceHostPipeFailureTest {
    @Test
    fun `host decoder rejects malformed broker request and truncated frame body`() {
        val invalidSignature = byteArrayOf(0, 0, 0, 0, 0, 2, 5, 0)
        val malformed = assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkServiceHost.decodeRequestFrameBody(
                DataInputStream(ByteArrayInputStream(invalidSignature)),
                invalidSignature.size,
            )
        }
        assertTrue(malformed.message.orEmpty().contains("signature"))

        assertThrows(EOFException::class.java) {
            WindowsNetworkServiceHost.decodeRequestFrameBody(
                DataInputStream(ByteArrayInputStream(byteArrayOf(0, 0, 0))),
                4,
            )
        }
    }

    @Test
    fun `host cleanup releases owner and closes named pipe after malformed request`() {
        val caller = WindowsPipeCaller("S-1-5-21-1-2-3-1001", sessionId = 2, processId = 41, local = true)
        val events = mutableListOf<String>()
        val request = ByteBuffer.allocate(8).putInt(0).putShort(2).put(5).put(0).array()

        assertThrows(IllegalArgumentException::class.java) {
            try {
                WindowsNetworkServiceHost.decodeRequestFrameBody(
                    DataInputStream(ByteArrayInputStream(request)),
                    request.size,
                )
            } finally {
                WindowsNetworkPipeCleanup.close(
                    caller = caller,
                    releaseOwner = { events += "release:${it.processId}" },
                    recordFailure = { category, _ -> events += "failure:$category" },
                    traceClosed = { events += "trace-closed" },
                    disconnect = { events += "disconnect" },
                    closeHandle = { events += "close" },
                    clearActivePipe = { events += "clear-active" },
                )
            }
        }

        assertEquals(
            listOf("release:41", "trace-closed", "disconnect", "close", "clear-active"),
            events,
        )
    }

    @Test
    fun `cleanup continues closing pipe and clears active handle when release and disconnect fail`() {
        val caller = WindowsPipeCaller("S-1-5-21-1-2-3-1001", sessionId = 2, processId = 41, local = true)
        val events = mutableListOf<String>()

        WindowsNetworkPipeCleanup.close(
            caller = caller,
            releaseOwner = { throw IllegalStateException("release failed") },
            recordFailure = { category, failure -> events += "failure:$category:${failure.message}" },
            traceClosed = { events += "trace-closed" },
            disconnect = {
                events += "disconnect"
                error("disconnect failed")
            },
            closeHandle = { events += "close" },
            clearActivePipe = { events += "clear-active" },
        )

        assertEquals(
            listOf(
                "failure:DISCONNECT:release failed",
                "trace-closed",
                "disconnect",
                "failure:PIPE_DISCONNECT:disconnect failed",
                "close",
                "clear-active",
            ),
            events,
        )
    }

    @Test
    fun `cleanup without authenticated caller skips owner release but still closes pipe`() {
        val events = mutableListOf<String>()

        WindowsNetworkPipeCleanup.close(
            caller = null,
            releaseOwner = { events += "release:${it.processId}" },
            recordFailure = { category, _ -> events += "failure:$category" },
            traceClosed = { events += "trace-closed" },
            disconnect = { events += "disconnect" },
            closeHandle = { events += "close" },
            clearActivePipe = { events += "clear-active" },
        )

        assertEquals(listOf("trace-closed", "disconnect", "close", "clear-active"), events)
    }

    @Test
    fun `cleanup continues after trace and handle close failures`() {
        val events = mutableListOf<String>()

        WindowsNetworkPipeCleanup.close(
            caller = null,
            releaseOwner = { events += "release:${it.processId}" },
            recordFailure = { category, failure -> events += "failure:$category:${failure.message}" },
            traceClosed = {
                events += "trace-closed"
                error("trace failed")
            },
            disconnect = { events += "disconnect" },
            closeHandle = {
                events += "close"
                error("close failed")
            },
            clearActivePipe = { events += "clear-active" },
        )

        assertEquals(
            listOf(
                "trace-closed",
                "disconnect",
                "close",
                "failure:PIPE_CLOSE:close failed",
                "clear-active",
            ),
            events,
        )
    }
}

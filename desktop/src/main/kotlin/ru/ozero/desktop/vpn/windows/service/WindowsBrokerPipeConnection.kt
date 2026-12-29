package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.WString
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient.Api

internal data class WindowsPipeWaitResult(val succeeded: Boolean, val errorCode: Int)

/** Retries only the transient no-name window while the service recreates its pipe instance. */
internal object WindowsPipeAvailability {
    private const val ERROR_FILE_NOT_FOUND = 2
    private val retryDelayNanos = TimeUnit.MILLISECONDS.toNanos(50)

    fun await(
        timeoutMillis: Long,
        wait: (Int) -> WindowsPipeWaitResult,
        nowNanos: () -> Long = System::nanoTime,
        sleepNanos: (Long) -> Unit = { nanos ->
            val millis = TimeUnit.NANOSECONDS.toMillis(nanos)
            val remainder = (nanos - TimeUnit.MILLISECONDS.toNanos(millis)).toInt()
            Thread.sleep(millis, remainder)
        },
    ) {
        require(timeoutMillis in 1..Int.MAX_VALUE.toLong()) { "Named-pipe wait timeout must be valid" }
        val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val startedAt = nowNanos()
        var lastError = ERROR_FILE_NOT_FOUND
        while (true) {
            val remainingNanos = timeoutNanos - (nowNanos() - startedAt)
            val waitMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos)
            if (remainingNanos <= 0 || waitMillis <= 0) break
            val result = wait(waitMillis.toInt())
            if (result.succeeded) return
            lastError = result.errorCode
            if (lastError != ERROR_FILE_NOT_FOUND) break
            val remainingAfterWait = timeoutNanos - (nowNanos() - startedAt)
            if (remainingAfterWait <= 0) break
            sleepNanos(minOf(retryDelayNanos, remainingAfterWait))
        }
        throw unavailable(lastError)
    }

    private fun unavailable(errorCode: Int) =
        IllegalStateException("Installed Ozero network service is unavailable (Win32 error $errorCode)")
}

internal interface WindowsBrokerPipe : AutoCloseable {
    fun exchange(request: WindowsNetworkBrokerProtocol.Request): WindowsNetworkBrokerProtocol.Response

    fun exchangeAllowRejection(request: WindowsNetworkBrokerProtocol.Request): WindowsNetworkBrokerProtocol.Response =
        exchange(request)

    /** Returns false only after a well-formed, correlated broker response rejects Stop. */
    fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean = exchange(request).ok
}

internal interface WindowsNetworkBrokerTransport : WindowsBrokerPipe {
    fun exchange(request: WindowsNetworkBrokerProtocol.Request, onStage: (String) -> Unit):
        WindowsNetworkBrokerProtocol.Response
}

internal interface WindowsBrokerControlPipe : WindowsNetworkBrokerTransport, WindowsCancellableBrokerPipe

internal fun retireFailedPipe(connection: WindowsBrokerPipe, failure: Throwable) {
    if (connection is WindowsAbortableBrokerPipe) {
        runCatching(connection::abort).onFailure(failure::addSuppressed)
    }
    runCatching(connection::close).onFailure(failure::addSuppressed)
}

internal class WindowsBrokerPipeConnection private constructor(
    private val handle: Pointer,
    private val api: Api,
) : WindowsBrokerControlPipe {
    private val input = DataInputStream(HandleInputStream(handle, api))
    private val output = DataOutputStream(HandleOutputStream(handle, api))

    @Synchronized
    override fun exchange(request: WindowsNetworkBrokerProtocol.Request): WindowsNetworkBrokerProtocol.Response =
        exchange(request) {}

    @Synchronized
    override fun exchange(
        request: WindowsNetworkBrokerProtocol.Request,
        onStage: (String) -> Unit,
    ): WindowsNetworkBrokerProtocol.Response = exchangeResponse(request, onStage, rejectNegativeResponse = true)

    @Synchronized
    override fun exchangeAllowRejection(
        request: WindowsNetworkBrokerProtocol.Request,
    ): WindowsNetworkBrokerProtocol.Response = exchangeResponse(request, {}, rejectNegativeResponse = false)

    @Synchronized
    override fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean =
        exchangeResponse(request, {}, rejectNegativeResponse = false).ok

    private fun exchangeResponse(
        request: WindowsNetworkBrokerProtocol.Request,
        onStage: (String) -> Unit,
        rejectNegativeResponse: Boolean,
    ): WindowsNetworkBrokerProtocol.Response {
        onStage("request-write-entered")
        WindowsNetworkBrokerProtocol.writeFrame(output, WindowsNetworkBrokerProtocol.encode(request))
        onStage("request-write-complete")
        onStage("response-read-entered")
        val response = WindowsNetworkBrokerProtocol.decodeResponse(WindowsNetworkBrokerProtocol.readFrame(input))
        onStage("response-decoded")
        require(response.requestId == request.requestId) {
            "Windows network service response did not match request"
        }
        onStage("response-correlated")
        if (!response.ok) {
            onStage("response-rejected-code-${response.errorCode}")
            if (rejectNegativeResponse) {
                throw RouteConfigurationException(
                    "Windows network service rejected request (${response.errorCode})",
                )
            }
        }
        return response
    }

    override fun close() {
        api.close(handle)
    }

    override fun cancelPendingIo() {
        api.cancelControlIo(handle)
    }

    companion object {
        private const val PIPE = "\\\\.\\pipe\\OzeroNetworkBroker"
        private const val PACKET_PIPE = "\\\\.\\pipe\\OzeroNetworkPacket"
        private const val DIRECT_PIPE = "\\\\.\\pipe\\OzeroNetworkDirect-"
        private const val WAIT_TIMEOUT = 10_000
        private const val GENERIC_READ = 0x80000000.toInt()
        private const val GENERIC_WRITE = 0x40000000
        private const val OPEN_EXISTING = 3

        /** Injectable native boundary for deterministic SCM and pipe tests. */
        internal fun open(
            api: Api,
            onStage: (String) -> Unit = {},
            requireWindows: Boolean = true,
        ): WindowsBrokerPipeConnection {
            check(!requireWindows || System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
                "Windows network service is available only on Windows"
            }
            onStage("wait-pipe-entered")
            WindowsPipeAvailability.await(
                timeoutMillis = WAIT_TIMEOUT.toLong(),
                wait = { remainingMillis ->
                    val waitSucceeded = api.waitNamedPipe(WString(PIPE), remainingMillis) != 0
                    val waitError = if (waitSucceeded) 0 else api.lastError()
                    onStage("wait-pipe-returned succeeded=$waitSucceeded win32Error=$waitError")
                    WindowsPipeWaitResult(waitSucceeded, waitError)
                },
            )
            onStage("create-pipe-handle-entered")
            val handle = api.createFile(
                WString(PIPE), GENERIC_READ or GENERIC_WRITE, 0, Pointer.NULL,
                OPEN_EXISTING, 0, Pointer.NULL,
            )
            val opened = handle != null && Pointer.nativeValue(handle) != -1L
            val openError = if (opened) 0 else api.lastError()
            onStage("create-pipe-handle-returned succeeded=$opened win32Error=$openError")
            check(opened) {
                "Could not connect to installed Ozero network service"
            }
            try {
                onStage("service-identity-check-entered")
                api.verifyServiceServer(handle, onStage)
                onStage("service-identity-verified")
                return WindowsBrokerPipeConnection(handle, api)
            } catch (failure: Throwable) {
                api.close(handle)
                throw failure
            }
        }

        internal fun openPacket(
            api: Api,
            leaseId: UUID,
            requireWindows: Boolean = true,
        ): WindowsPacketClientChannel = openData(api, leaseId, PACKET_PIPE, requireWindows)

        internal fun openDirect(flowId: UUID): WindowsPacketClientChannel =
            openData(Api(), flowId, DIRECT_PIPE + flowId, requireWindows = true)

        private fun openData(
            api: Api,
            leaseId: UUID,
            pipeName: String,
            requireWindows: Boolean,
        ): WindowsPacketClientChannel {
            check(!requireWindows || System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
                "Windows packet service is available only on Windows"
            }
            WindowsPipeAvailability.await(WAIT_TIMEOUT.toLong(), wait = { timeout ->
                val succeeded = api.waitNamedPipe(WString(pipeName), timeout) != 0
                WindowsPipeWaitResult(succeeded, if (succeeded) 0 else api.lastError())
            })
            val handle = api.createFile(
                WString(pipeName), GENERIC_READ or GENERIC_WRITE, 0, Pointer.NULL,
                OPEN_EXISTING, 0x40000000, Pointer.NULL,
            )
            check(handle != null && Pointer.nativeValue(handle) != 0L && Pointer.nativeValue(handle) != -1L) {
                "Could not connect to installed Windows packet service"
            }
            var channel: PacketClientChannel? = null
            try {
                api.verifyServiceServer(handle) {}
                val active = PacketClientChannel(handle, api)
                channel = active
                active.output.writeLong(leaseId.mostSignificantBits)
                active.output.writeLong(leaseId.leastSignificantBits)
                active.output.flush()
                active.awaitReady()
                return active
            } catch (failure: WindowsPacketStartFailure) {
                val cleanup = channel?.let { active -> AutoCloseable { active.release() } }
                    ?: AutoCloseable {
                        failure.retained.close()
                        api.closePacketHandle(handle)
                    }
                failPacketOpen(failure, cleanup, failure.cause ?: failure)
            } catch (failure: Throwable) {
                val cleanup = channel?.let { active -> AutoCloseable { active.release() } }
                    ?: AutoCloseable { api.closePacketHandle(handle) }
                failPacketOpen(failure, cleanup, failure)
            }
        }
    }
}

private class PacketClientChannel(private val handle: Pointer, private val api: Api) : WindowsPacketClientChannel {
    private val io = api.newPacketIo(handle)
    override val input = DataInputStream(io.input)
    override val output = DataOutputStream(io.output)
    private var aborted = false
    private var released = false

    fun awaitReady() {
        val response = ByteArray(1)
        check(io.read(response, 0, 1, 5_000) == 1 && response[0] == 1.toByte()) {
            "Windows packet service did not authenticate the lease"
        }
    }

    @Synchronized
    override fun close() {
        if (aborted || released) return
        io.cancel()
        aborted = true
    }

    @Synchronized
    override fun release() {
        if (released) return
        close()
        io.close()
        api.closePacketHandle(handle)
        released = true
    }
}

private class HandleInputStream(private val handle: Pointer, private val api: Api) : java.io.InputStream() {
    override fun read(): Int {
        val byte = ByteArray(1)
        return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 0xff
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val memory = Memory(length.toLong())
        val count = api.read(handle, memory, length)
        if (count == 0) return -1
        memory.read(0, buffer, offset, count)
        return count
    }
}

private class HandleOutputStream(private val handle: Pointer, private val api: Api) : java.io.OutputStream() {
    override fun write(value: Int) = write(byteArrayOf(value.toByte()))
    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        var written = 0
        while (written < length) {
            val size = minOf(length - written, 16 * 1024)
            val memory = Memory(size.toLong())
            memory.write(0, buffer, offset + written, size)
            val count = api.write(handle, memory, size)
            check(count > 0) { "Windows network service pipe write made no progress" }
            written += count
        }
    }
}

private fun failPacketOpen(failure: Throwable, cleanup: AutoCloseable, cause: Throwable): Nothing {
    try {
        cleanup.close()
    } catch (cleanupFailure: Throwable) {
        failure.addSuppressed(cleanupFailure)
        throw WindowsPacketStartFailure(cleanup, failure)
    }
    throw cause
}

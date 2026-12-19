package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.WString
import java.util.concurrent.CancellationException
import ru.ozero.desktop.vpn.windows.WindowsAmneziaWarpServiceProcessInspector

internal class WindowsWarpHandshake(
    private val open: (String) -> Pipe? = { WindowsWarpUapiPipe.open(it) },
    private val nanoTime: () -> Long = System::nanoTime,
    private val epochSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    private val sleep: (Long) -> Unit = Thread::sleep,
    private val cancelled: () -> Boolean = { false },
) {
    internal interface Pipe : AutoCloseable {
        fun request(): Boolean
        fun read(buffer: Memory, offset: Int, remaining: Int): Int
    }

    fun await(tunnelName: String, installedAt: Long): Boolean {
        require(tunnelName.matches(Regex("ozero[a-zA-Z0-9]{9}"))) { "Invalid WARP tunnel identity" }
        val start = nanoTime()
        fun active(): Boolean {
            if (Thread.currentThread().isInterrupted || cancelled()) {
                throw CancellationException("WARP handshake check cancelled")
            }
            return nanoTime() - start < TIMEOUT_NANOS
        }
        try {
            while (active()) {
                val timestamp = requestTimestamp(tunnelName, ::active)
                val now = epochSeconds()
                if (active() && isRecent(timestamp, installedAt, now)) {
                    return true
                }
                if (active()) sleep(100)
            }
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("WARP handshake check interrupted")
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            return false
        }
        return false
    }

    private fun isRecent(timestamp: Long?, installedAt: Long, now: Long): Boolean =
        timestamp != null && timestamp in installedAt..now && now - timestamp <= MAX_AGE_SECONDS

    private fun requestTimestamp(tunnelName: String, active: () -> Boolean): Long? =
        open(tunnelName)?.use { pipe ->
            if (pipe.request()) readTimestamp(pipe, active) else null
        }

    private fun readTimestamp(pipe: Pipe, active: () -> Boolean): Long? = Memory(MAX_REPLY.toLong()).use { buffer ->
        try {
            readReply(pipe, active, buffer)
        } finally {
            buffer.clear()
        }
    }

    private fun readReply(pipe: Pipe, active: () -> Boolean, buffer: Memory): Long? {
        var used = 0
        while (used < MAX_REPLY && active()) {
            val read = pipe.read(buffer, used, MAX_REPLY - used)
            if (read !in 0..(MAX_REPLY - used)) return null
            if (read == 0) {
                sleep(10)
                continue
            }
            used += read
            if (used >= 2 && buffer.getByte(used - 1L) == LF && buffer.getByte(used - 2L) == LF) {
                return parse(buffer, used)
            }
        }
        return null
    }

    // UAPI replies include private keys. Never convert whole lines or the reply to managed strings.
    private fun parse(buffer: Memory, size: Int): Long? {
        var start = 0
        var timestamp: Long? = null
        for (end in 0 until size) {
            if (buffer.getByte(end.toLong()) != LF) continue
            fun matches(prefix: String) = end - start >= prefix.length &&
                prefix.indices.all { buffer.getByte((start + it).toLong()).toInt() == prefix[it].code }
            when {
                end == start -> return null
                matches("errno=") -> return timestamp.takeIf {
                    end == size - 2 && end - start == 7 && matches("errno=0")
                }
                matches(TIME_KEY) -> {
                    if (timestamp != null || end - start - TIME_KEY.length !in 1..11) return null
                    timestamp = parseSeconds(buffer, start + TIME_KEY.length, end) ?: return null
                }
            }
            start = end + 1
        }
        return null
    }

    private fun parseSeconds(buffer: Memory, start: Int, end: Int): Long? {
        var seconds = 0L
        for (i in start until end) {
            val digit = buffer.getByte(i.toLong()).toInt() - '0'.code
            if (digit !in 0..9) return null
            seconds = seconds * 10 + digit
        }
        return seconds.takeIf { it != 0L }
    }

    private companion object {
        const val TIMEOUT_NANOS = 2_000_000_000L
        const val MAX_AGE_SECONDS = 30L
        const val MAX_REPLY = 128 * 1024
        const val LF: Byte = 10
        const val TIME_KEY = "last_handshake_time_sec="
    }
}

internal class WindowsWarpUapiPipe private constructor(
    private val handle: Pointer,
    private val tunnel: String,
    private val calls: WindowsNetworkServiceNativeCalls,
    private val ownsPipe: (String, Int) -> Boolean,
) : WindowsWarpHandshake.Pipe {
    override fun request(): Boolean = Memory(4).use { value ->
        if (calls.kernelInt("GetNamedPipeServerProcessId", arrayOf(handle, value)) == 0) return false
        if (!ownsPipe(tunnel, value.getInt(0))) return false
        value.setInt(0, PIPE_NOWAIT)
        if (calls.kernelInt("SetNamedPipeHandleState", arrayOf(handle, value, null, null)) == 0) return false
        Memory(REQUEST.size.toLong()).use { request ->
            request.write(0, REQUEST, 0, REQUEST.size)
            calls.kernelInt("WriteFile", arrayOf(handle, request, REQUEST.size, value, null)) != 0 &&
                value.getInt(0) == REQUEST.size
        }
    }

    override fun read(buffer: Memory, offset: Int, remaining: Int): Int = Memory(4).use { count ->
        if (calls.kernelInt("PeekNamedPipe", arrayOf(handle, null, 0, null, count, null)) == 0) return -1
        val available = count.getInt(0)
        if (available == 0) return 0
        if (available !in 1..remaining) return -1
        val target = buffer.share(offset.toLong())
        if (calls.kernelInt("ReadFile", arrayOf(handle, target, available, count, null)) == 0) return -1
        count.getInt(0)
    }

    override fun close() {
        calls.kernelInt("CloseHandle", arrayOf(handle))
    }

    companion object {
        private const val PIPE_NOWAIT = 1
        private const val OPEN_EXISTING = 3
        private const val SECURITY_SQOS_PRESENT = 0x00100000
        private const val GENERIC_READ_WRITE = -1073741824
        private val REQUEST = "get=1\n\n".toByteArray(Charsets.US_ASCII)

        fun open(
            tunnel: String,
            calls: WindowsNetworkServiceNativeCalls = JnaWindowsNetworkServiceNativeCalls(),
            ownsPipe: (String, Int) -> Boolean = WindowsAmneziaWarpServiceProcessInspector::ownsPipe,
        ): WindowsWarpHandshake.Pipe? {
            val name = WString("""\\.\pipe\ProtectedPrefix\Administrators\AmneziaWG\$tunnel""")
            val handle = calls.kernelPointer(
                "CreateFileW",
                arrayOf(name, GENERIC_READ_WRITE, 0, null, OPEN_EXISTING, SECURITY_SQOS_PRESENT, null),
            ) ?: return null
            if (Pointer.nativeValue(handle) == -1L) return null
            return WindowsWarpUapiPipe(handle, tunnel, calls, ownsPipe)
        }
    }
}

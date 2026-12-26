package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.io.IOException
import java.time.Instant

internal interface WindowsDirectProcessGuard : AutoCloseable {
    fun hasExited(): Boolean
    fun terminate()
}

internal class WindowsDirectProcessCleanupFailure(val retained: AutoCloseable, cause: Throwable) :
    IOException("Classifier process cleanup is pending", cause)

/** Holds the original process object, preventing PID reuse before scoped termination or cleanup. */
internal class WindowsDirectOwnedProcess private constructor(
    private val handle: Pointer,
    private val native: WindowsNetworkServiceNativeCalls,
) : WindowsDirectProcessGuard {
    private var closed = false

    @Synchronized
    override fun hasExited(): Boolean {
        check(!closed) { "Classifier process handle is closed" }
        return when (native.kernelInt("WaitForSingleObject", arrayOf(handle, 0))) {
            WAIT_OBJECT_0 -> true
            WAIT_TIMEOUT -> false
            else -> throw IOException("Classifier process state is unavailable")
        }
    }

    @Synchronized
    override fun terminate() {
        if (hasExited()) return
        if (native.kernelInt("TerminateProcess", arrayOf(handle, 1)) == 0 && !hasExited()) {
            throw IOException("Classifier process termination failed")
        }
        if (native.kernelInt("WaitForSingleObject", arrayOf(handle, TERMINATE_TIMEOUT_MILLIS)) != WAIT_OBJECT_0) {
            throw IOException("Classifier process termination is pending")
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        if (native.kernelInt("CloseHandle", arrayOf(handle)) == 0) throw IOException("Classifier handle close failed")
        closed = true
    }

    companion object {
        fun open(caller: WindowsPipeCaller, pid: Long, started: Instant): WindowsDirectProcessGuard =
            open(caller, pid, started, JnaWindowsNetworkServiceNativeCalls())

        internal fun open(
            caller: WindowsPipeCaller,
            pid: Long,
            started: Instant,
            native: WindowsNetworkServiceNativeCalls,
        ): WindowsDirectProcessGuard {
            caller.requireInteractiveLocal()
            require(pid in 1..Int.MAX_VALUE.toLong())
            val handle = native.kernelPointer("OpenProcess", arrayOf(PROCESS_ACCESS, 0, pid.toInt()))
            if (handle == null || Pointer.nativeValue(handle) == 0L || Pointer.nativeValue(handle) == -1L) {
                throw IOException("Classifier process handle is unavailable")
            }
            val owner = WindowsDirectOwnedProcess(handle, native)
            try {
                require(!owner.hasExited()) { "Classifier process has exited" }
                require(creationTime(handle, native).toEpochMilli() == started.toEpochMilli()) {
                    "Classifier process creation time changed"
                }
                verifyToken(caller, handle, native)
                require(!owner.hasExited()) { "Classifier process has exited" }
                return owner
            } catch (failure: Throwable) {
                try {
                    owner.close()
                } catch (closeFailure: Throwable) {
                    failure.addSuppressed(closeFailure)
                    throw WindowsDirectProcessCleanupFailure(owner, failure)
                }
                throw failure
            }
        }

        private fun creationTime(handle: Pointer, native: WindowsNetworkServiceNativeCalls): Instant {
            val created = Memory(8)
            val exited = Memory(8)
            val kernel = Memory(8)
            val user = Memory(8)
            if (native.kernelInt("GetProcessTimes", arrayOf(handle, created, exited, kernel, user)) == 0) {
                throw IOException("Classifier process creation time is unavailable")
            }
            val ticks = created.getLong(0)
            require(ticks >= WINDOWS_EPOCH_TICKS) { "Classifier process creation time is invalid" }
            val epochTicks = ticks - WINDOWS_EPOCH_TICKS
            return Instant.ofEpochSecond(epochTicks / TICKS_PER_SECOND, (epochTicks % TICKS_PER_SECOND) * 100)
        }

        private fun verifyToken(caller: WindowsPipeCaller, process: Pointer, native: WindowsNetworkServiceNativeCalls) {
            val tokenOut = Memory(Native.POINTER_SIZE.toLong())
            if (native.advapiInt("OpenProcessToken", arrayOf(process, TOKEN_QUERY, tokenOut)) == 0) {
                throw IOException("Classifier token is unavailable")
            }
            val token = checkNotNull(tokenOut.getPointer(0))
            val verification = runCatching { verifyTokenInformation(caller, token, native) }
            val closeFailure = if (native.kernelInt("CloseHandle", arrayOf(token)) == 0) {
                IOException("Classifier token handle close failed")
            } else {
                null
            }
            val verificationFailure = verification.exceptionOrNull()
            if (verificationFailure != null) {
                if (closeFailure != null) verificationFailure.addSuppressed(closeFailure)
                throw verificationFailure
            }
            if (closeFailure != null) throw closeFailure
        }

        private fun verifyTokenInformation(
            caller: WindowsPipeCaller,
            token: Pointer,
            native: WindowsNetworkServiceNativeCalls,
        ) {
            val user = Memory(2048)
            val returned = Memory(4)
            if (native.advapiInt("GetTokenInformation", arrayOf(token, TOKEN_USER, user, 2048, returned)) == 0) {
                throw IOException("Classifier token user is unavailable")
            }
            val textOut = Memory(Native.POINTER_SIZE.toLong())
            if (native.advapiInt("ConvertSidToStringSidW", arrayOf(user.getPointer(0), textOut)) == 0) {
                throw IOException("Classifier token user is invalid")
            }
            val text = checkNotNull(textOut.getPointer(0))
            val sid = try {
                text.getWideString(0)
            } finally {
                native.kernelPointer("LocalFree", arrayOf(text))
            }
            val session = Memory(4)
            val sessionRead = native.advapiInt(
                "GetTokenInformation", arrayOf(token, TOKEN_SESSION_ID, session, 4, returned),
            )
            if (sessionRead == 0) throw IOException("Classifier token session is unavailable")
            require(sid == caller.userSid && session.getInt(0) == caller.sessionId) {
                "Classifier process belongs to another user session"
            }
        }

        private const val PROCESS_ACCESS = 0x00101001 // SYNCHRONIZE | QUERY_LIMITED_INFORMATION | TERMINATE
        private const val TOKEN_QUERY = 0x0008
        private const val TOKEN_USER = 1
        private const val TOKEN_SESSION_ID = 12
        private const val WAIT_OBJECT_0 = 0
        private const val WAIT_TIMEOUT = 258
        private const val TERMINATE_TIMEOUT_MILLIS = 5_000
        private const val WINDOWS_EPOCH_TICKS = 116_444_736_000_000_000L
        private const val TICKS_PER_SECOND = 10_000_000L
    }
}

package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Pointer
import com.sun.jna.Memory
import java.io.IOException

/** Retains the kernel process object so its PID cannot be reassigned to another client. */
internal interface WindowsAutoOwner : AutoCloseable {
    fun hasExited(): Boolean
    fun watch(onExit: () -> Unit)
}

internal class WindowsAutoOwnerHandle private constructor(
    private val handle: Pointer,
    private val native: WindowsNetworkServiceNativeCalls,
) : WindowsAutoOwner {
    private var closed = false
    private var watching = false
    private var watcher: Thread? = null

    @Synchronized
    override fun hasExited(): Boolean {
        check(!closed) { "Auto owner handle is closed" }
        return when (native.kernelInt("WaitForSingleObject", arrayOf(handle, 0))) {
            0 -> true
            258 -> false
            else -> throw IOException("Auto owner process state is unavailable")
        }
    }

    @Synchronized
    override fun watch(onExit: () -> Unit) {
        check(!closed && !watching)
        watching = true
        watcher = Thread({
            while (true) {
                val state = synchronized(this) {
                    if (closed) return@Thread
                    runCatching { hasExited() }.getOrNull()
                }
                if (state == true) {
                    onExit()
                }
                try {
                    Thread.sleep(250)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }, "ozero-windows-auto-owner").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        if (native.kernelInt("CloseHandle", arrayOf(handle)) == 0) throw IOException("Auto owner handle close failed")
        closed = true
        watcher?.interrupt()
        watcher = null
    }

    companion object {
        fun open(caller: WindowsPipeCaller): WindowsAutoOwner {
            return open(caller, JnaWindowsNetworkServiceNativeCalls())
        }

        internal fun open(caller: WindowsPipeCaller, native: WindowsNetworkServiceNativeCalls): WindowsAutoOwner {
            caller.requireInteractiveLocal()
            val expectedCreationTime = requireNotNull(caller.processCreationTime100ns) {
                "Auto owner process creation time is unavailable"
            }
            val handle = native.kernelPointer("OpenProcess", arrayOf(0x00101000, 0, caller.processId))
            if (handle == null || Pointer.nativeValue(handle) == 0L || Pointer.nativeValue(handle) == -1L) {
                throw IOException("Auto owner process handle is unavailable")
            }
            val owner = WindowsAutoOwnerHandle(handle, native)
            try {
                val created = Memory(8)
                val exited = Memory(8)
                val kernel = Memory(8)
                val user = Memory(8)
                if (native.kernelInt("GetProcessTimes", arrayOf(handle, created, exited, kernel, user)) == 0) {
                    throw IOException("Auto owner creation time is unavailable")
                }
                check(created.getLong(0) == expectedCreationTime) { "Auto owner process identity changed" }
                check(!owner.hasExited()) { "Auto owner has exited" }
                return owner
            } catch (failure: Throwable) {
                try {
                    owner.close()
                } catch (closeFailure: Throwable) {
                    failure.addSuppressed(closeFailure)
                }
                throw failure
            }
        }
    }
}

package ru.ozero.desktop

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.NativeLibrary

internal enum class WindowsElevationStatus {
    ELEVATED,
    UNELEVATED,
    UNKNOWN,
}

internal object WindowsElevationGate {
    fun shouldBlock(isWindows: Boolean, status: WindowsElevationStatus): Boolean =
        isWindows && status != WindowsElevationStatus.UNELEVATED

    fun currentStatus(): WindowsElevationStatus {
        if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            return WindowsElevationStatus.UNELEVATED
        }
        return runCatching(::queryElevation).getOrDefault(WindowsElevationStatus.UNKNOWN)
    }

    private fun queryElevation(): WindowsElevationStatus {
        val kernel32 = NativeLibrary.getInstance("kernel32")
        var advapi32: NativeLibrary? = null
        var token: com.sun.jna.Pointer? = null
        try {
            val advapi = NativeLibrary.getInstance("advapi32")
            advapi32 = advapi
            val process = kernel32.getFunction("GetCurrentProcess", Function.ALT_CONVENTION)
                .invokePointer(emptyArray())
            val tokenOutput = Memory(com.sun.jna.Native.POINTER_SIZE.toLong())
            tokenOutput.clear()
            val opened = advapi.getFunction("OpenProcessToken", Function.ALT_CONVENTION)
                .invokeInt(arrayOf(process, TOKEN_QUERY, tokenOutput))
            if (opened == 0) return WindowsElevationStatus.UNKNOWN
            token = tokenOutput.getPointer(0L)
                ?: return WindowsElevationStatus.UNKNOWN

            val elevation = Memory(Integer.BYTES.toLong())
            val returnedLength = Memory(Integer.BYTES.toLong())
            elevation.clear()
            returnedLength.clear()
            val queried = advapi.getFunction("GetTokenInformation", Function.ALT_CONVENTION)
                .invokeInt(arrayOf(token, TOKEN_ELEVATION, elevation, Integer.BYTES, returnedLength))
            if (queried == 0 || returnedLength.getInt(0L) < Integer.BYTES) {
                return WindowsElevationStatus.UNKNOWN
            }
            return if (elevation.getInt(0L) != 0) {
                WindowsElevationStatus.ELEVATED
            } else {
                WindowsElevationStatus.UNELEVATED
            }
        } finally {
            token?.let {
                kernel32.getFunction("CloseHandle", Function.ALT_CONVENTION).invokeInt(arrayOf(it))
            }
            advapi32?.dispose()
            kernel32.dispose()
        }
    }

    private const val TOKEN_QUERY = 0x0008
    private const val TOKEN_ELEVATION = 20
}

internal fun launchDesktopUi(
    isWindows: Boolean,
    status: WindowsElevationStatus,
    showBlockedMessage: () -> Unit,
    launch: () -> Unit,
) {
    if (WindowsElevationGate.shouldBlock(isWindows, status)) {
        showBlockedMessage()
    } else {
        launch()
    }
}

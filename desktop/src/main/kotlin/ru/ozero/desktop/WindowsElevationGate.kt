package ru.ozero.desktop

import com.sun.jna.Memory
import ru.ozero.desktop.vpn.windows.JnaWindowsLibrary
import ru.ozero.desktop.vpn.windows.WindowsLibraryCalls
import ru.ozero.desktop.vpn.windows.WindowsSystemLibraries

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
        return windowsStatus(
            kernel = { JnaWindowsLibrary(WindowsSystemLibraries.kernel32) },
            security = { JnaWindowsLibrary(WindowsSystemLibraries.advapi32) },
        )
    }

    internal fun windowsStatus(
        kernel: () -> WindowsLibraryCalls,
        security: () -> WindowsLibraryCalls,
    ): WindowsElevationStatus = runCatching {
        queryElevation(kernel(), security())
    }.getOrDefault(WindowsElevationStatus.UNKNOWN)

    private fun queryElevation(kernel32: WindowsLibraryCalls, advapi: WindowsLibraryCalls): WindowsElevationStatus {
        var token: com.sun.jna.Pointer? = null
        try {
            val process = kernel32.pointer("GetCurrentProcess")
            val tokenOutput = Memory(com.sun.jna.Native.POINTER_SIZE.toLong())
            tokenOutput.clear()
            val opened = advapi.int("OpenProcessToken", process, TOKEN_QUERY, tokenOutput)
            if (opened == 0) return WindowsElevationStatus.UNKNOWN
            token = tokenOutput.getPointer(0L)
                ?: return WindowsElevationStatus.UNKNOWN

            val elevation = Memory(Integer.BYTES.toLong())
            val returnedLength = Memory(Integer.BYTES.toLong())
            elevation.clear()
            returnedLength.clear()
            val queried = advapi.int(
                "GetTokenInformation", token, TOKEN_ELEVATION, elevation, Integer.BYTES, returnedLength,
            )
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
                kernel32.int("CloseHandle", it)
            }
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

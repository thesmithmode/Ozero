package ru.ozero.desktop

import com.sun.jna.Function
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.ptr.PointerByReference
import ru.ozero.desktop.vpn.windows.WindowsSystemLibraries

internal object WindowsPrivatePipeProbe {
    fun probe(): String = runCatching {
        val kernel = WindowsSystemLibraries.kernel32
        val advapi = WindowsSystemLibraries.advapi32
        val close = kernel.getFunction("CloseHandle", Function.ALT_CONVENTION)
        val token = PointerByReference()
        val process = kernel.getFunction("GetCurrentProcess", Function.ALT_CONVENTION).invokePointer(emptyArray())
        check(
            advapi.getFunction("OpenProcessToken", Function.ALT_CONVENTION)
                .invokeInt(arrayOf(process, 8, token)) != 0,
        )
        val sid = try {
            Advapi32Util.getTokenAccount(WinNT.HANDLE(token.value)).sidString
        } finally {
            close.invokeInt(arrayOf(token.value))
        }
        val descriptor = PointerByReference()
        check(
            advapi.getFunction("ConvertStringSecurityDescriptorToSecurityDescriptorW", Function.ALT_CONVENTION)
                .invokeInt(arrayOf(WString("D:P(A;;GA;;;$sid)"), 1, descriptor, Pointer.NULL)) != 0,
        )
        try {
            val attributes = WindowsPipeProbe.PipeSecurityAttributes().apply {
                securityDescriptor = descriptor.value
                inheritHandle = 0
                write()
            }
            val create = kernel.getFunction("CreatePipe", Function.ALT_CONVENTION)
            WindowsPipeProbe.probe(
                create = { read, write -> create.invokeInt(arrayOf(read, write, attributes.pointer, 0)) },
                lastError = Native::getLastError,
                close = { handle -> close.invokeInt(arrayOf(handle)) },
            )
        } finally {
            kernel.getFunction("LocalFree", Function.ALT_CONVENTION).invokePointer(arrayOf(descriptor.value))
        }
    }.getOrDefault("pipe-probe-unavailable")
}

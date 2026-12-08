package ru.ozero.desktop.vpn.windows

import com.sun.jna.NativeLibrary

internal object WindowsSystemLibraries {
    val kernel32: NativeLibrary by lazy { NativeLibrary.getInstance("kernel32") }
    val advapi32: NativeLibrary by lazy { NativeLibrary.getInstance("advapi32") }
    val crypt32: NativeLibrary by lazy { NativeLibrary.getInstance("crypt32") }
}

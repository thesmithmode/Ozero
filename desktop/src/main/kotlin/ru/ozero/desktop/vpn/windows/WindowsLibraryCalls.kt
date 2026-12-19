package ru.ozero.desktop.vpn.windows

import com.sun.jna.Function
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer

internal interface WindowsLibraryCalls {
    fun int(name: String, vararg arguments: Any?): Int
    fun pointer(name: String, vararg arguments: Any?): Pointer?
}

internal class JnaWindowsLibrary(private val library: NativeLibrary) : WindowsLibraryCalls {
    override fun int(name: String, vararg arguments: Any?): Int =
        library.getFunction(name, Function.ALT_CONVENTION).invokeInt(arguments)

    override fun pointer(name: String, vararg arguments: Any?): Pointer? =
        library.getFunction(name, Function.ALT_CONVENTION).invokePointer(arguments)
}

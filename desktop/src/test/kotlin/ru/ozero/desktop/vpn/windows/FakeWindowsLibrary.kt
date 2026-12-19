package ru.ozero.desktop.vpn.windows

import com.sun.jna.Pointer

internal class FakeWindowsLibrary : WindowsLibraryCalls {
    val calls = mutableListOf<String>()
    var onInt: (String, Array<out Any?>) -> Int = { name, _ -> error("Unexpected call to $name") }
    var onPointer: (String, Array<out Any?>) -> Pointer? = { name, _ -> error("Unexpected call to $name") }

    override fun int(name: String, vararg arguments: Any?): Int {
        calls += name
        return onInt(name, arguments)
    }

    override fun pointer(name: String, vararg arguments: Any?): Pointer? {
        calls += name
        return onPointer(name, arguments)
    }
}

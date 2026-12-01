package ru.ozero.desktop.vpn.windows

import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsEgressGuardJnaStructureTest {
    @Test
    fun `provider data structure supports JNA default and pointer construction`() {
        val structure = Class.forName(
            "ru.ozero.desktop.vpn.windows.WindowsEgressGuard\$ByteBlob",
        )
        val constructors = structure.declaredConstructors

        assertEquals(2, constructors.size)
        assertTrue(constructors.any { it.parameterCount == 0 })
        assertTrue(constructors.any { it.parameterTypes.contentEquals(arrayOf(Pointer::class.java)) })
    }
}

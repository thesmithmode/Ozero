package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsHevJobProcessHandleValidationTest {
    @Test
    fun `native handle validation rejects null null pointer and invalid handle sentinel`() {
        val companion = WindowsHevJobProcess::class.java.getField("Companion").get(null)
        val validHandle = companion.javaClass.declaredMethods.single { it.name == "validHandle" }
        validHandle.isAccessible = true

        assertFalse(validHandle.invoke(companion, null) as Boolean)
        assertFalse(validHandle.invoke(companion, Pointer.NULL) as Boolean)
        assertFalse(validHandle.invoke(companion, Pointer.createConstant(-1L)) as Boolean)
        assertTrue(validHandle.invoke(companion, Pointer.createConstant(42L)) as Boolean)
    }
}

package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Pointer
import com.sun.jna.WString
import java.io.IOException
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.windows.WindowsLibraryCalls

class WindowsSystemOwnedCreationTest {
    @Test
    fun `directory creation passes only system owner and does not change existing objects`() {
        val native = FakeCalls()
        val creator = WindowsSystemOwnedCreation(native, native)
        creator.createDirectory(Path.of("C:\\protected\\new"))
        assertEquals("O:SY", native.sddl)
        assertEquals(
            listOf("lock-parent", "check-parent", "descriptor", "create-directory", "free", "close"),
            native.events,
        )
        native.events.clear()
        native.failDirectory = true
        assertThrows(IOException::class.java) { creator.createDirectory(Path.of("C:\\protected\\existing")) }
        assertEquals(
            listOf("lock-parent", "check-parent", "descriptor", "create-directory", "free", "close"),
            native.events,
        )
    }

    @Test
    fun `file creation requests create new and system owner`() {
        val native = FakeCalls()
        val creator = WindowsSystemOwnedCreation(native, native)
        creator.createFile(Path.of("C:\\protected\\new.exe")).close()
        assertEquals("O:SY", native.sddl)
        assertEquals(1, native.disposition)
        assertEquals(
            listOf("lock-parent", "check-parent", "descriptor", "create-file", "free", "close", "close"),
            native.events,
        )
    }

    @Test
    fun `reparse parent is rejected before creating anything`() {
        val native = FakeCalls().apply { parentAttributes = 0x410 }
        val creator = WindowsSystemOwnedCreation(native, native)
        assertThrows(IOException::class.java) { creator.createDirectory(Path.of("C:\\protected\\new")) }
        assertEquals(listOf("lock-parent", "check-parent", "close"), native.events)
    }

    @Test
    fun `existing file fails create new without changing it`() {
        val native = FakeCalls().apply { failFile = true }
        val creator = WindowsSystemOwnedCreation(native, native)
        assertThrows(IOException::class.java) { creator.createFile(Path.of("C:\\protected\\existing")) }
        assertEquals(1, native.disposition)
        assertEquals(
            listOf("lock-parent", "check-parent", "descriptor", "create-file", "free", "close"),
            native.events,
        )
    }

    private class FakeCalls : WindowsLibraryCalls {
        val events = mutableListOf<String>()
        var sddl = ""
        var disposition = 0
        var failDirectory = false
        var failFile = false
        var parentAttributes = 0x10
        override fun int(name: String, vararg arguments: Any?): Int = when (name) {
            "ConvertStringSecurityDescriptorToSecurityDescriptorW" -> {
                sddl = (arguments[0] as WString).toString()
                (arguments[2] as Pointer).setPointer(0, Pointer.createConstant(42))
                events += "descriptor"
                1
            }
            "CreateDirectoryW" -> {
                events += "create-directory"
                if (failDirectory) 0 else 1
            }
            "GetFileInformationByHandle" -> {
                events += "check-parent"
                (arguments[1] as Pointer).setInt(0, parentAttributes)
                1
            }
            "CloseHandle" -> {
                events += "close"
                1
            }
            else -> error("Unexpected call: $name")
        }
        override fun pointer(name: String, vararg arguments: Any?): Pointer? = when (name) {
            "CreateFileW" -> {
                val creation = arguments[4] as Int
                if (creation == 3) {
                    events += "lock-parent"
                    assertEquals(3, arguments[2])
                    Pointer.createConstant(44)
                } else {
                    events += "create-file"
                    disposition = creation
                    if (failFile) Pointer.createConstant(-1L) else Pointer.createConstant(43)
                }
            }
            "LocalFree" -> {
                events += "free"
                null
            }
            else -> error("Unexpected call: $name")
        }
    }
}

package ru.ozero.desktop.vpn.windows

import com.sun.jna.Function
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS

class WindowsSystemLibrariesTest {
    @Test
    @EnabledOnOs(OS.LINUX)
    fun `Windows libraries fail to load when accessed on Linux`() {
        assertThrows(UnsatisfiedLinkError::class.java) { WindowsSystemLibraries.kernel32 }
        assertThrows(UnsatisfiedLinkError::class.java) { WindowsSystemLibraries.advapi32 }
        assertThrows(UnsatisfiedLinkError::class.java) { WindowsSystemLibraries.crypt32 }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `all shared Windows libraries expose their expected native entrypoints`() {
        WindowsSystemLibraries.kernel32.getFunction("GetCurrentProcessId", Function.ALT_CONVENTION)
        WindowsSystemLibraries.advapi32.getFunction("OpenProcessToken", Function.ALT_CONVENTION)
        WindowsSystemLibraries.crypt32.getFunction("CryptProtectData", Function.ALT_CONVENTION)
    }
}

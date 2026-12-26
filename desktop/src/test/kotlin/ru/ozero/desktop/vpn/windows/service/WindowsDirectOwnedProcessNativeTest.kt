package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Native
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS

@EnabledOnOs(OS.WINDOWS)
class WindowsDirectOwnedProcessNativeTest {
    @Test
    fun `verified process handle rejects wrong identity and terminates its original child`() {
        val native = JnaWindowsNetworkServiceNativeCalls()
        val caller = currentCaller(native)
        val powershell = Path.of(
            checkNotNull(System.getenv("SystemRoot")), "System32", "WindowsPowerShell", "v1.0", "powershell.exe",
        )
        val child = ProcessBuilder(
            powershell.toString(), "-NoProfile", "-NonInteractive", "-Command", "[Console]::ReadLine()",
        ).start()
        try {
            val started = child.toHandle().info().startInstant().orElseThrow()
            assertThrows(IllegalArgumentException::class.java) {
                WindowsDirectOwnedProcess.open(
                    caller.copy(sessionId = caller.sessionId + 1), child.pid(), started, native,
                )
            }
            assertThrows(IllegalArgumentException::class.java) {
                WindowsDirectOwnedProcess.open(caller, child.pid(), started.plusSeconds(1), native)
            }
            val guard = WindowsDirectOwnedProcess.open(caller, child.pid(), started, native)
            try {
                assertFalse(guard.hasExited())
                guard.terminate()
                assertTrue(guard.hasExited())
                assertTrue(child.waitFor(5, TimeUnit.SECONDS))
            } finally {
                guard.close()
            }
        } finally {
            child.destroyForcibly()
            child.waitFor(5, TimeUnit.SECONDS)
        }
    }

    private fun currentCaller(native: WindowsNetworkServiceNativeCalls): WindowsPipeCaller {
        val pid = ProcessHandle.current().pid().toInt()
        val process = checkNotNull(native.kernelPointer("GetCurrentProcess", emptyArray()))
        val tokenOut = Memory(Native.POINTER_SIZE.toLong())
        check(native.advapiInt("OpenProcessToken", arrayOf(process, 8, tokenOut)) != 0)
        val token = checkNotNull(tokenOut.getPointer(0))
        try {
            val info = Memory(2048)
            val returned = Memory(4)
            check(native.advapiInt("GetTokenInformation", arrayOf(token, 1, info, 2048, returned)) != 0)
            val sidOut = Memory(Native.POINTER_SIZE.toLong())
            check(native.advapiInt("ConvertSidToStringSidW", arrayOf(info.getPointer(0), sidOut)) != 0)
            val sidPointer = checkNotNull(sidOut.getPointer(0))
            val sid = try {
                sidPointer.getWideString(0)
            } finally {
                native.kernelPointer("LocalFree", arrayOf(sidPointer))
            }
            val session = Memory(4)
            check(native.kernelInt("ProcessIdToSessionId", arrayOf(pid, session)) != 0)
            return WindowsPipeCaller(sid, session.getInt(0), pid, true)
        } finally {
            native.kernelInt("CloseHandle", arrayOf(token))
        }
    }
}

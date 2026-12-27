package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsNetworkServiceHostCallerIdentityMatrixTest {
    @Test
    fun `active console caller returns null for no logged in session`() {
        val native = NativeFake().apply { activeSessionId = -1 }
        val caller = WindowsNetworkServiceHost.WinApi(native).activeConsoleCaller()
        assertEquals(null, caller)
        assertEquals(0, native.wtsQueryCalls)
    }

    @Test
    fun `active console caller reads user sid closes its token and returns interactive identity`() {
        val native = NativeFake()
        val host = WindowsNetworkServiceHost.WinApi(native)

        val caller = host.activeConsoleCaller()

        assertEquals(WindowsPipeCaller(USER_SID, sessionId = 7, processId = 1, local = true), caller)
        assertEquals(listOf("query-token", "token-user", "sid-to-text", "free-sid-text", "close-token"), native.events)
    }

    @Test
    fun `active console caller propagates token query failure without a token to close`() {
        val native = NativeFake().apply { queryTokenResult = 0 }
        val failure = assertThrows(IllegalStateException::class.java) {
            WindowsNetworkServiceHost.WinApi(native).activeConsoleCaller()
        }

        assertTrue(failure.message.orEmpty().contains("active local Windows user"))
        assertEquals(listOf("query-token"), native.events)
    }

    @Test
    fun `installed UI image path comparison is case insensitive and rejects mismatch`() {
        val native = NativeFake()
        val host = WindowsNetworkServiceHost.WinApi(native, programFiles = { "C:\\Program Files" })

        host.verifyInstalledUiProcess(Pointer(0x66))
        assertTrue(native.events.contains("query-image"))

        native.imagePath = "C:\\Program Files\\Other\\Ozero.exe"
        val failure = assertThrows(IllegalArgumentException::class.java) {
            host.verifyInstalledUiProcess(Pointer(0x66))
        }
        assertTrue(failure.message.orEmpty().contains("installed Ozero"))
    }

    @Test
    fun `installed UI image lookup rejects missing ProgramFiles and Win32 failure`() {
        val native = NativeFake()
        val unavailable = WindowsNetworkServiceHost.WinApi(native, programFiles = { null })
        assertThrows(IllegalStateException::class.java) {
            unavailable.verifyInstalledUiProcess(Pointer(0x66))
        }

        native.queryImageResult = 0
        val failure = assertThrows(IllegalStateException::class.java) {
            WindowsNetworkServiceHost.WinApi(native, programFiles = { "C:\\Program Files" })
                .verifyInstalledUiProcess(Pointer(0x66))
        }
        assertTrue(failure.message.orEmpty().contains("query-caller-image-name"))
    }

    @Test
    fun `pipe caller authentication validates session and interactive group then reverts impersonation`() {
        val native = NativeFake()
        val host = WindowsNetworkServiceHost.WinApi(native, programFiles = { "C:\\Program Files" })
        val allowed = WindowsPipeCaller(USER_SID, sessionId = 7, processId = 1, local = true)

        val caller = host.authenticateCaller(Pointer(0x44), allowed, pid = 12)

        assertEquals(
            WindowsPipeCaller(
                USER_SID, sessionId = 7, processId = 12, local = true,
                processCreationTime100ns = 123456L,
            ),
            caller,
        )
        assertTrue(native.events.indexOf("revert") > native.events.indexOf("open-process"))
        assertEquals(1, native.events.count { it == "close-token" })
        assertEquals(1, native.events.count { it == "close-process" })
    }

    @Test
    fun `authentication rejects unavailable process creation time and closes process`() {
        val native = NativeFake().apply { processTimesResult = 0 }
        val host = WindowsNetworkServiceHost.WinApi(native, programFiles = { "C:\\Program Files" })
        val allowed = WindowsPipeCaller(USER_SID, sessionId = 7, processId = 1, local = true)
        assertThrows(IllegalStateException::class.java) { host.authenticateCaller(Pointer(0x44), allowed, pid = 12) }
        assertEquals(1, native.events.count { it == "close-process" })
        assertTrue("revert" in native.events)
    }

    @Test
    fun `pipe caller authentication rejects mismatched token session and still reverts impersonation`() {
        val native = NativeFake().apply { tokenSessionId = 8 }
        val host = WindowsNetworkServiceHost.WinApi(native, programFiles = { "C:\\Program Files" })
        val allowed = WindowsPipeCaller(USER_SID, sessionId = 7, processId = 1, local = true)

        val failure = assertThrows(IllegalArgumentException::class.java) {
            host.authenticateCaller(Pointer(0x44), allowed, pid = 12)
        }

        assertTrue(failure.message.orEmpty().contains("process and token sessions"))
        assertTrue(native.events.contains("revert"))
        assertEquals(1, native.events.count { it == "close-token" })
        assertFalse(native.events.contains("open-process"))
    }

    private class NativeFake : WindowsNetworkServiceNativeCalls {
        val events = mutableListOf<String>()
        var queryTokenResult = 1
        var queryImageResult = 1
        var processTimesResult = 1
        var tokenSessionId = 7
        var activeSessionId = 7
        var imagePath = "c:/program files/ozero/ozero.exe"
        var wtsQueryCalls = 0
        private val token = Pointer(0x11)
        private val sid = Memory(16)
        private val sidText = Memory((USER_SID.length + 1L) * Native.WCHAR_SIZE).apply { setWideString(0, USER_SID) }
        private val interactiveSid = Memory(16)

        override fun kernelInt(name: String, arguments: Array<out Any?>): Int = when (name) {
            "WTSGetActiveConsoleSessionId" -> activeSessionId
            "CloseHandle" -> {
                events += if (arguments[0] == token) "close-token" else "close-process"
                1
            }
            "ProcessIdToSessionId" -> {
                (arguments[1] as Memory).setInt(0, 7)
                1
            }
            "GetProcessTimes" -> {
                (arguments[1] as Memory).setLong(0, 123456L)
                processTimesResult
            }
            "QueryFullProcessImageNameW" -> {
                events += "query-image"
                if (queryImageResult != 0) (arguments[2] as Memory).setWideString(0, imagePath)
                queryImageResult
            }
            else -> error("Unexpected kernel call $name")
        }

        override fun advapiInt(name: String, arguments: Array<out Any?>): Int = when (name) {
            "GetTokenInformation" -> {
                when (arguments[1] as Int) {
                    1 -> {
                        events += "token-user"
                        (arguments[2] as Memory).setPointer(0, sid)
                    }
                    12 -> (arguments[2] as Memory).setInt(0, tokenSessionId)
                    else -> error("Unexpected token information class ${arguments[1]}")
                }
                1
            }
            "ConvertSidToStringSidW" -> {
                events += "sid-to-text"
                (arguments[1] as Memory).setPointer(0, sidText)
                1
            }
            "ConvertStringSidToSidW" -> {
                (arguments[1] as Memory).setPointer(0, interactiveSid)
                1
            }
            "CheckTokenMembership" -> {
                (arguments[2] as Memory).setInt(0, 1)
                1
            }
            "ImpersonateNamedPipeClient" -> 1
            "OpenThreadToken" -> {
                (arguments[3] as Memory).setPointer(0, token)
                1
            }
            "RevertToSelf" -> {
                events += "revert"
                1
            }
            else -> error("Unexpected advapi call $name")
        }

        override fun kernelPointer(name: String, arguments: Array<out Any?>): Pointer? = when (name) {
            "GetCurrentThread" -> Pointer(0x22)
            "OpenProcess" -> {
                events += "open-process"
                Pointer(0x33)
            }
            "LocalFree" -> {
                events += "free-sid-text"
                null
            }
            else -> error("Unexpected kernel pointer call $name")
        }

        override fun advapiPointer(name: String, arguments: Array<out Any?>): Pointer? =
            error("Unexpected advapi pointer call $name")

        override fun wtsInt(name: String, arguments: Array<out Any?>): Int = when (name) {
            "WTSQueryUserToken" -> {
                wtsQueryCalls++
                events += "query-token"
                if (queryTokenResult != 0) (arguments[1] as Memory).setPointer(0, token)
                queryTokenResult
            }
            else -> error("Unexpected WTS call $name")
        }

        override fun lastError(): Int = 5
    }

    private companion object {
        const val USER_SID = "S-1-5-21-10-20-30-1001"
    }
}

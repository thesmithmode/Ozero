package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsNetworkServiceHostAuthenticationFailureMatrixTest {
    @Test
    fun `authentication failure matrix reverts impersonation and releases every acquired native handle`() {
        val allowed = WindowsPipeCaller(USER_SID, sessionId = 7, processId = 1, local = true)
        val cases = listOf(
            Case("process-session", listOf("process-session"), false),
            Case("impersonate", listOf("process-session", "impersonate"), false),
            Case("current-thread", listOf("process-session", "impersonate", "current-thread", "revert"), true),
            Case("open-token", listOf("process-session", "impersonate", "current-thread", "open-token", "revert"), true),
            Case("token-user", listOf("process-session", "impersonate", "current-thread", "open-token", "token-user", "close-token", "revert"), true),
            Case("sid-to-text", listOf("process-session", "impersonate", "current-thread", "open-token", "token-user", "sid-to-text", "close-token", "revert"), true),
            Case("token-session", listOf("process-session", "impersonate", "current-thread", "open-token", "token-user", "sid-to-text", "free-user-sid", "token-session", "close-token", "revert"), true),
            Case("session-mismatch", listOf("process-session", "impersonate", "current-thread", "open-token", "token-user", "sid-to-text", "free-user-sid", "token-session", "close-token", "revert"), true, tokenSessionId = 8),
            Case("sid-mismatch", listOf("process-session", "impersonate", "current-thread", "open-token", "token-user", "sid-to-text", "free-user-sid", "token-session", "close-token", "revert"), true, sidText = "S-1-5-18"),
            Case("interactive-group", listOf("process-session", "impersonate", "current-thread", "open-token", "token-user", "sid-to-text", "free-user-sid", "token-session", "interactive-sid", "membership", "free-group-sid", "close-token", "revert"), true, member = false),
            Case("open-process", listOf("process-session", "impersonate", "current-thread", "open-token", "token-user", "sid-to-text", "free-user-sid", "token-session", "interactive-sid", "membership", "free-group-sid", "open-process", "close-token", "revert"), true, processOpen = false),
            Case("image-query", listOf("process-session", "impersonate", "current-thread", "open-token", "token-user", "sid-to-text", "free-user-sid", "token-session", "interactive-sid", "membership", "free-group-sid", "open-process", "image-query", "close-process", "close-token", "revert"), true, imagePath = "C:\\Other\\Ozero.exe"),
        )

        cases.forEach { case ->
            val native = AuthenticationFake(case)
            val host = WindowsNetworkServiceHost.WinApi(native, programFiles = { "C:\\Program Files" })
            val failure = assertThrows(RuntimeException::class.java) {
                host.authenticateCaller(Pointer(0x44), allowed, pid = 12)
            }
            assertTrue(failure.message.orEmpty().isNotBlank(), case.name)
            assertEquals(case.events, native.events, case.name)
            assertEquals(case.reverted, native.events.contains("revert"), case.name)
        }
    }

    @Test
    fun `active console identity closes acquired token when token information lookup fails`() {
        val native = AuthenticationFake(Case("token-user", emptyList(), true))
        val failure = assertThrows(IllegalStateException::class.java) {
            WindowsNetworkServiceHost.WinApi(native).activeConsoleCaller()
        }
        assertTrue(failure.message.orEmpty().contains("active local Windows user"))
        assertTrue(native.events.contains("close-token"))
    }

    private data class Case(
        val name: String,
        val events: List<String>,
        val reverted: Boolean,
        val tokenSessionId: Int = 7,
        val sidText: String = USER_SID,
        val member: Boolean = true,
        val processOpen: Boolean = true,
        val imagePath: String = "C:/Program Files/Ozero/Ozero.exe",
    )

    private class AuthenticationFake(private val case: Case) : WindowsNetworkServiceNativeCalls {
        val events = mutableListOf<String>()
        private val token = Pointer(0x11)
        private val sid = Memory(16)
        private val interactiveSid = Memory(16)
        private val sidText = Memory((case.sidText.length + 1L) * Native.WCHAR_SIZE)
            .apply { setWideString(0, case.sidText) }

        override fun kernelInt(name: String, arguments: Array<out Any?>): Int = when (name) {
            "WTSGetActiveConsoleSessionId" -> 7
            "ProcessIdToSessionId" -> {
                events += "process-session"
                (arguments[1] as Memory).setInt(0, 7)
                if (case.name == "process-session") 0 else 1
            }
            "QueryFullProcessImageNameW" -> {
                events += "image-query"
                (arguments[2] as Memory).setWideString(0, case.imagePath)
                if (case.name == "image-query") 0 else 1
            }
            "CloseHandle" -> {
                events += if (arguments[0] == token) "close-token" else "close-process"
                1
            }
            else -> error("Unexpected kernel32 call $name")
        }

        override fun advapiInt(name: String, arguments: Array<out Any?>): Int = when (name) {
            "ImpersonateNamedPipeClient" -> {
                events += "impersonate"
                if (case.name == "impersonate") 0 else 1
            }
            "OpenThreadToken" -> {
                events += "open-token"
                if (case.name == "open-token") 0 else {
                    (arguments[3] as Memory).setPointer(0, token)
                    1
                }
            }
            "GetTokenInformation" -> when (arguments[1] as Int) {
                1 -> {
                    events += "token-user"
                    if (case.name == "token-user") 0 else {
                        (arguments[2] as Memory).setPointer(0, sid)
                        1
                    }
                }
                12 -> {
                    events += "token-session"
                    if (case.name == "token-session") 0 else {
                        (arguments[2] as Memory).setInt(0, case.tokenSessionId)
                        1
                    }
                }
                else -> error("Unexpected token information class ${arguments[1]}")
            }
            "ConvertSidToStringSidW" -> {
                events += "sid-to-text"
                if (case.name == "sid-to-text") 0 else {
                    (arguments[1] as Memory).setPointer(0, sidText)
                    1
                }
            }
            "ConvertStringSidToSidW" -> {
                events += "interactive-sid"
                (arguments[1] as Memory).setPointer(0, interactiveSid)
                1
            }
            "CheckTokenMembership" -> {
                events += "membership"
                (arguments[2] as Memory).setInt(0, if (case.member) 1 else 0)
                1
            }
            "RevertToSelf" -> {
                events += "revert"
                1
            }
            else -> error("Unexpected advapi32 call $name")
        }

        override fun kernelPointer(name: String, arguments: Array<out Any?>): Pointer? = when (name) {
            "GetCurrentThread" -> {
                events += "current-thread"
                if (case.name == "current-thread") null else Pointer(0x22)
            }
            "OpenProcess" -> {
                events += "open-process"
                if (case.processOpen) Pointer(0x33) else null
            }
            "LocalFree" -> {
                events += if (arguments[0] == interactiveSid) "free-group-sid" else "free-user-sid"
                null
            }
            else -> error("Unexpected kernel32 pointer call $name")
        }

        override fun advapiPointer(name: String, arguments: Array<out Any?>): Pointer? =
            error("Unexpected advapi32 pointer call $name")

        override fun wtsInt(name: String, arguments: Array<out Any?>): Int = when (name) {
            "WTSQueryUserToken" -> {
                events += "query-token"
                (arguments[1] as Memory).setPointer(0, token)
                1
            }
            else -> error("Unexpected WTS call $name")
        }

        override fun lastError(): Int = 5
    }

    private companion object {
        const val USER_SID = "S-1-5-21-10-20-30-1001"
    }
}

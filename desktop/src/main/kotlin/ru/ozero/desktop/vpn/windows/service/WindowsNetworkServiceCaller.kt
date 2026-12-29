package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkServiceHost.WinApi

private const val FATAL_IMPERSONATION_REVERT_EXIT_CODE = 70

internal fun WinApi.activeConsoleCaller(): WindowsPipeCaller? {
    val sessionId = nativeCalls.kernelInt("WTSGetActiveConsoleSessionId", emptyArray())
    if (sessionId == -1) return null
    val tokenOut = Memory(Native.POINTER_SIZE.toLong())
    check(nativeCalls.wtsInt("WTSQueryUserToken", arrayOf(sessionId, tokenOut)) != 0) {
        "Could not identify the active local Windows user"
    }
    val token = tokenOut.getPointer(0)
    try {
        val info = Memory(2048)
        val returned = Memory(4)
        check(nativeCalls.advapiInt("GetTokenInformation", arrayOf(token, 1, info, 2048, returned)) != 0) {
            "Could not read the active local Windows user"
        }
        return WindowsPipeCaller(
            userSid = sidToString(info.getPointer(0)),
            sessionId = sessionId,
            processId = 1,
            local = true,
        )
    } finally {
        nativeCalls.kernelInt("CloseHandle", arrayOf(token))
    }
}

internal fun WinApi.namedPipeClientProcessId(pipe: Pointer): Int {
    val processId = Memory(4)
    requireWin32Success(
        "named-pipe-client-process-id",
        nativeCalls.kernelInt("GetNamedPipeClientProcessId", arrayOf(pipe, processId)),
    )
    return processId.getInt(0)
}

internal fun WinApi.authenticateCaller(
    pipe: Pointer,
    allowedCaller: WindowsPipeCaller,
    pid: Int,
): WindowsPipeCaller {
    val session = Memory(4)
    requireWin32Success(
        "process-id-to-session-id",
        nativeCalls.kernelInt("ProcessIdToSessionId", arrayOf(pid, session)),
    )
    requireWin32Success(
        "impersonate-named-pipe-client",
        nativeCalls.advapiInt("ImpersonateNamedPipeClient", arrayOf(pipe)),
    )
    val authentication = runCatching {
        val tokenOut = Memory(Native.POINTER_SIZE.toLong())
        val currentThread = checkNotNull(nativeCalls.kernelPointer("GetCurrentThread", emptyArray())) {
            "Could not identify current Windows service thread"
        }
        requireWin32Success(
            "open-thread-token",
            nativeCalls.advapiInt("OpenThreadToken", arrayOf(currentThread, 0x0008, 1, tokenOut)),
        )
        val token = tokenOut.getPointer(0)
        try {
            authenticatedToken(token, session, allowedCaller, pid)
        } finally {
            nativeCalls.kernelInt("CloseHandle", arrayOf(token))
        }
    }
    val reverted = nativeCalls.advapiInt("RevertToSelf", emptyArray())
    if (reverted == 0) {
        Runtime.getRuntime().halt(FATAL_IMPERSONATION_REVERT_EXIT_CODE)
    }
    return authentication.getOrThrow()
}

private fun WinApi.authenticatedToken(
    token: Pointer, session: Memory, allowedCaller: WindowsPipeCaller, pid: Int,
): WindowsPipeCaller {
    val tokenInfo = Memory(2048)
    val returned = Memory(4)
    requireWin32Success(
        "get-caller-token-user",
        nativeCalls.advapiInt("GetTokenInformation", arrayOf(token, 1, tokenInfo, 2048, returned)),
    )
    val sidText = sidToString(tokenInfo.getPointer(0))
    val tokenSession = Memory(4)
    requireWin32Success(
        "get-caller-token-session",
        nativeCalls.advapiInt("GetTokenInformation", arrayOf(token, 12, tokenSession, 4, returned)),
    )
    require(tokenSession.getInt(0) == session.getInt(0)) {
        "Named-pipe caller process and token sessions do not match"
    }
    require(sidText == allowedCaller.userSid && session.getInt(0) == allowedCaller.sessionId) {
        "Named-pipe caller is outside the active local user session"
    }
    require(isInteractiveToken(token)) { "Named-pipe caller is not an interactive user" }
    val processCreationTime = callerProcessCreationTime(pid)
    return WindowsPipeCaller(
        sidText, session.getInt(0), pid, local = true,
        processCreationTime100ns = processCreationTime,
    ).also { it.requireInteractiveLocal() }
}

private fun WinApi.callerProcessCreationTime(pid: Int): Long {
    val process = nativeCalls.kernelPointer("OpenProcess", arrayOf(0x1000, 0, pid))
    if (process == null || Pointer.nativeValue(process) == 0L) {
        throw win32Failure("open-caller-process", nativeCalls.lastError())
    }
    return try {
        verifyInstalledUiProcess(process)
        val created = Memory(8)
        requireWin32Success(
            "get-caller-process-times",
            nativeCalls.kernelInt("GetProcessTimes", arrayOf(process, created, Memory(8), Memory(8), Memory(8))),
        )
        created.getLong(0)
    } finally {
        nativeCalls.kernelInt("CloseHandle", arrayOf(process))
    }
}

private fun WinApi.sidToString(sid: Pointer): String {
    val sidTextOut = Memory(Native.POINTER_SIZE.toLong())
    requireWin32Success(
        "convert-caller-sid",
        nativeCalls.advapiInt("ConvertSidToStringSidW", arrayOf(sid, sidTextOut)),
    )
    val sidTextPointer = sidTextOut.getPointer(0)
    return try {
        sidTextPointer.getWideString(0)
    } finally {
        nativeCalls.kernelPointer("LocalFree", arrayOf(sidTextPointer))
    }
}

private fun WinApi.isInteractiveToken(token: Pointer): Boolean {
    val groupSidOut = Memory(Native.POINTER_SIZE.toLong())
    val interactiveSid = Memory(("S-1-5-4".length + 1L) * Native.WCHAR_SIZE)
    interactiveSid.setWideString(0, "S-1-5-4")
    requireWin32Success(
        "convert-interactive-sid",
        nativeCalls.advapiInt("ConvertStringSidToSidW", arrayOf(interactiveSid, groupSidOut)),
    )
    val sid = groupSidOut.getPointer(0)
    try {
        val member = Memory(4)
        requireWin32Success(
            "check-interactive-token-membership",
            nativeCalls.advapiInt("CheckTokenMembership", arrayOf(token, sid, member)),
        )
        return member.getInt(0) != 0
    } finally {
        nativeCalls.kernelPointer("LocalFree", arrayOf(sid))
    }
}

internal fun WinApi.verifyInstalledUiProcess(process: Pointer) {
    val path = Memory(32 * 1024L)
    val chars = Memory(4).also { it.setInt(0, 16 * 1024) }
    requireWin32Success(
        "query-caller-image-name",
        nativeCalls.kernelInt("QueryFullProcessImageNameW", arrayOf(process, 0, path, chars)),
    )
    val actual = path.getWideString(0).replace('/', '\\')
    val programFiles = programFiles()
        ?: throw IllegalStateException("ProgramFiles is required for the Windows network service")
    val expected = "$programFiles\\Ozero\\Ozero.exe".replace('/', '\\')
    require(actual.equals(expected, ignoreCase = true)) {
        "Named-pipe caller is not the installed Ozero desktop application"
    }
}

package ru.ozero.desktop.vpn.linux

private val AUTH_AGENT_EXIT_CODES = 80..86
private const val PKEXEC_AUTHORIZATION_DENIED = 126
private const val PKEXEC_ERROR = 127

internal fun isLinuxHelperAuthorizationExit(exitCode: Int): Boolean =
    exitCode in AUTH_AGENT_EXIT_CODES ||
        exitCode == PKEXEC_AUTHORIZATION_DENIED ||
        exitCode == PKEXEC_ERROR

internal fun linuxHelperAuthorizationExitCode(exitCode: Int): String? = when (exitCode) {
    80 -> AUTH_AGENT_DISPLAY_UNAVAILABLE
    81 -> AUTH_AGENT_REGISTRATION_FAILED
    82 -> AUTH_AGENT_SECURITY_FAILED
    83 -> AUTH_AGENT_LAUNCH_FAILED
    84 -> AUTH_AGENT_REQUEST_REJECTED
    85 -> AUTH_AGENT_NO_PROMPT
    86 -> AUTH_AGENT_AUTHENTICATION_FAILED
    PKEXEC_AUTHORIZATION_DENIED -> POLKIT_CANCELLED
    PKEXEC_ERROR -> POLKIT_FAILED
    else -> null
}

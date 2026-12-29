package ru.ozero.desktop.vpn.windows.service

internal enum class WindowsVerifiedLeaseKind { WARP, HEV }

/** Identity is derived by the pipe transport from the connected process token, never from IPC data. */
internal data class WindowsPipeCaller(
    val userSid: String,
    val sessionId: Int,
    val processId: Int,
    val local: Boolean,
    val processCreationTime100ns: Long? = null,
) {
    fun requireInteractiveLocal() {
        require(
            local && sessionId > 0 && processId > 0 && userSid.matches(Regex("S-1-(?:[0-9]+-)+[0-9]+")),
        ) {
            "The broker accepts only authenticated local interactive callers"
        }
    }
}

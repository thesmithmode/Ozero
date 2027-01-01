package ru.ozero.app

internal enum class OzeroProcessKind(
    val nativeLibrary: String?,
    val initializeMainServices: Boolean,
    val dumpExitReasons: Boolean,
) {
    MAIN(nativeLibrary = "gojni", initializeMainServices = true, dumpExitReasons = true),
    WARP_ENGINE(nativeLibrary = "am-go", initializeMainServices = false, dumpExitReasons = false),
    ISOLATED_ENGINE(nativeLibrary = null, initializeMainServices = false, dumpExitReasons = false),
}

internal fun classifyOzeroProcessName(processName: String?): OzeroProcessKind {
    if (processName == null) return OzeroProcessKind.MAIN

    return when {
        listOf(
            ":engine_singbox",
            ":engine_singbox_probe",
            ":engine_opera_tun",
            ":engine_gfvpn",
        ).any { suffix -> processName.endsWith(suffix) } -> OzeroProcessKind.ISOLATED_ENGINE
        processName.endsWith(":engine_warp") -> OzeroProcessKind.WARP_ENGINE
        else -> OzeroProcessKind.MAIN
    }
}

internal fun processNameFromCmdline(bytes: ByteArray): String {
    val end = bytes.indexOf(0.toByte())
    return String(bytes, 0, if (end < 0) bytes.size else end, Charsets.UTF_8)
}

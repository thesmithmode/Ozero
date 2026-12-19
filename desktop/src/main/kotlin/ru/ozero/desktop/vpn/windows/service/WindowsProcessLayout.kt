package ru.ozero.desktop.vpn.windows.service

/** Win32 SECURITY_ATTRIBUTES, JOBOBJECT_EXTENDED_LIMIT_INFORMATION and STARTUPINFOW layout. */
internal class WindowsProcessLayout(pointerSize: Int) {
    init {
        require(pointerSize == 4 || pointerSize == 8) { "Unsupported Windows pointer size" }
    }

    val descriptorOffset = pointerSize.toLong()
    val inheritOffset = pointerSize * 2L
    val securitySize = pointerSize * 3L
    val jobLimitsSize = if (pointerSize == 8) 144L else 112L
    val startupSize = if (pointerSize == 8) 104L else 68L
    val flagsOffset = if (pointerSize == 8) 60L else 44L
    val stdinOffset = startupSize - pointerSize * 3L
}

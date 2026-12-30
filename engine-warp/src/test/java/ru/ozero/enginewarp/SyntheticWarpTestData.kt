package ru.ozero.enginewarp

import java.util.Base64

internal fun syntheticBase64Key(byte: Byte): String =
    Base64.getEncoder().encodeToString(ByteArray(32) { byte })

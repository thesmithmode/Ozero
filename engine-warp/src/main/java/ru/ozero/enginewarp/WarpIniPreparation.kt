package ru.ozero.enginewarp

internal fun stripIpv6FromIni(ini: String): String {
    val out = StringBuilder()
    ini.lineSequence().forEachIndexed { idx, line ->
        if (idx > 0) out.append('\n')
        val eq = line.indexOf('=')
        if (eq <= 0) {
            out.append(line)
            return@forEachIndexed
        }
        val key = line.substring(0, eq).trim().lowercase()
        if (key != "address" && key != "allowedips" && key != "dns") {
            out.append(line)
            return@forEachIndexed
        }
        val value = line.substring(eq + 1)
        val ipv4Items = value.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.contains(':') }
        if (ipv4Items.isEmpty()) {
            return@forEachIndexed
        }
        val indent = line.takeWhile { it.isWhitespace() }
        val keyText = line.substring(indent.length, eq).trimEnd()
        out.append(indent).append(keyText).append(" = ").append(ipv4Items.joinToString(", "))
    }
    return out.toString()
}

internal fun applyEndpointToRawIni(rawIni: String, resolvedEndpoint: String): String =
    rawIni.lineSequence().joinToString("\n") { line ->
        val eqIdx = line.indexOf('=')
        if (eqIdx > 0 && line.substring(0, eqIdx).trim().equals("Endpoint", ignoreCase = true)) {
            val indent = line.takeWhile { it.isWhitespace() }
            "${indent}Endpoint = $resolvedEndpoint"
        } else {
            line
        }
    }

internal fun appendSocks5Inbound(ini: String, socksPort: Int): String {
    val trimmed = ini.trimEnd()
    return "$trimmed\n\n[Socks5]\nBindAddress = 127.0.0.1:$socksPort\n"
}

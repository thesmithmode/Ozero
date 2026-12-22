package ru.ozero.desktop.engines.masque

import java.io.InputStream
import java.io.OutputStream

private val SUCCESS_STATUS = Regex("HTTP/1\\.[01] 200(?: [^\\r\\n]*)?\\r\\n")
private val TRACE_REQUEST =
    "GET /cdn-cgi/trace HTTP/1.1\r\nHost: 1.1.1.1\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII)

/** Require an application response through the authenticated TLS connection. */
internal fun verifyMasqueHttpExchange(input: InputStream, output: OutputStream): Boolean {
    output.write(TRACE_REQUEST)
    output.flush()
    val status = StringBuilder()
    repeat(128) {
        val next = input.read()
        if (next < 0) return false
        status.append(next.toChar())
        if (next == '\n'.code) return SUCCESS_STATUS.matches(status)
    }
    return false
}

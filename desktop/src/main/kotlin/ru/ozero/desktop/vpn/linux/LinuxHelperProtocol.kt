package ru.ozero.desktop.vpn.linux

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import org.json.JSONObject

private val READY_METADATA_FIELDS = setOf("ready", "pid", "port", "token")

internal fun parseLinuxHelperReady(result: JSONObject): LinuxHelperReady {
    if (result.keys().asSequence().any { it !in READY_METADATA_FIELDS }) {
        throw LinuxHelperBrokerException("Linux helper returned unexpected readiness metadata")
    }
    val readyValue = if (result.has("ready")) {
        result.opt("ready") as? String
            ?: throw LinuxHelperBrokerException("Linux helper returned invalid readiness metadata")
    } else {
        null
    }
    val pid = result.optionalReadyPid()
    val port = result.optionalReadyPort()
    val token = result.optionalReadyToken()
    return LinuxHelperReady(readyValue, pid, port, token)
}

private fun JSONObject.optionalReadyToken(): ByteArray? {
    val encoded = if (has("token")) {
        opt("token") as? String
            ?: throw LinuxHelperBrokerException("Linux helper returned invalid session credentials")
    } else {
        null
    }
    return encoded?.let {
        LinuxHelperRelayToken.decodeAndClear(it.toByteArray(Charsets.US_ASCII))
            ?: throw LinuxHelperBrokerException("Linux helper returned invalid session credentials")
    }
}

private fun JSONObject.optionalReadyPid(): Long? = if (has("pid")) {
    integer("pid")?.takeIf { it > 0 }
        ?: throw LinuxHelperBrokerException("Linux helper returned an invalid process identity")
} else {
    null
}

private fun JSONObject.optionalReadyPort(): Int? = if (has("port")) {
    integer("port")?.takeIf { it in 1L..65_535 }?.toInt()
        ?: throw LinuxHelperBrokerException("Linux helper returned an invalid port")
} else {
    null
}

internal fun readLinuxHelperBoundedLine(input: InputStream, maxBytes: Int): String {
    val bytes = ByteArrayOutputStream()
    while (true) {
        val value = input.read()
        if (value < 0) throw EOFException("Linux helper session broker closed its output")
        if (value == '\n'.code) {
            val line = bytes.toByteArray()
            val length = if (line.lastOrNull() == '\r'.code.toByte()) line.size - 1 else line.size
            return try {
                line.decodeToString(endIndex = length, throwOnInvalidSequence = true)
            } catch (invalid: java.nio.charset.CharacterCodingException) {
                throw LinuxHelperBrokerException("Linux helper returned an invalid protocol frame", invalid)
            }
        }
        if (bytes.size() >= maxBytes) {
            throw LinuxHelperBrokerException("Linux helper frame exceeded its size limit")
        }
        bytes.write(value)
    }
}

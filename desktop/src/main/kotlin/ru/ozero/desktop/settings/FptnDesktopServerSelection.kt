package ru.ozero.desktop.settings

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import ru.ozero.desktop.engines.fptn.FptnDesktopServer

internal data class FptnServerSelectionResolution(
    val server: FptnDesktopServer?,
    val serverId: String?,
)

internal object FptnDesktopServerSelection {
    fun resolve(savedId: String?, servers: List<FptnDesktopServer>): FptnServerSelectionResolution {
        val selected = servers.firstOrNull { serverId(it) == savedId } ?: servers.firstOrNull()
        return FptnServerSelectionResolution(selected, selected?.let(::serverId))
    }

    fun serverId(server: FptnDesktopServer): String {
        val digest = MessageDigest.getInstance("SHA-256")
        listOf(
            "ozero-fptn-server-v1",
            server.host,
            server.port.toString(),
            server.md5Fingerprint,
        ).forEach { value ->
            val bytes = value?.toByteArray(StandardCharsets.UTF_8)
            digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes?.size ?: -1).array())
            if (bytes != null) digest.update(bytes)
        }
        return "fptn-" + digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }
}

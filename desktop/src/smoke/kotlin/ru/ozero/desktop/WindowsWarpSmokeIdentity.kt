package ru.ozero.desktop

import com.sun.jna.platform.win32.Crypt32Util
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.XECPublicKey
import java.util.Base64
import java.util.HexFormat

internal class WindowsWarpSmokeIdentity(val privateKey: String, val peerPublicKey: String) {
    fun commitment(): String {
        val bytes = "$privateKey\n$peerPublicKey".toByteArray(Charsets.US_ASCII)
        return try {
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        } finally {
            bytes.fill(0)
        }
    }

    companion object {
        const val RESOURCE = "/ozero-windows-rollback-binding.sha256"
        private const val BLOB_LIMIT = 4096

        fun fresh(): WindowsWarpSmokeIdentity {
            val peer = KeyPairGenerator.getInstance("X25519").generateKeyPair().public as XECPublicKey
            val raw = peer.u.toByteArray().reversedArray().copyOf(32)
            return WindowsWarpSmokeIdentity(freshWarpSmokePrivateKey(), Base64.getEncoder().encodeToString(raw))
        }

        fun packageBinding(): String? = WindowsWarpSmokeIdentity::class.java.getResourceAsStream(RESOURCE)?.use {
            val value = it.readNBytes(65).toString(Charsets.US_ASCII)
            require(value.matches(Regex("[0-9a-f]{64}"))) { "Invalid Windows acceptance binding" }
            value
        }

        // Only the limited test client opens this per-user protected input; the service uses packageBinding().
        fun client(binding: String?): WindowsWarpSmokeIdentity {
            if (binding == null) return fresh()
            val path = Path.of(
                checkNotNull(System.getenv("OZERO_WINDOWS_WARP_IDENTITY_FILE")) {
                    "Missing Windows acceptance client identity"
                }
            )
            require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) { "Invalid Windows acceptance client input" }
            val blob = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(BLOB_LIMIT + 1) }
            require(blob.size in 1..BLOB_LIMIT) { "Invalid Windows acceptance identity size" }
            val clear = Crypt32Util.cryptUnprotectData(blob)
            try {
                val fields = clear.toString(Charsets.US_ASCII).split('\n')
                check(fields.size == 2 && fields.all { it.matches(Regex("[A-Za-z0-9+/]{43}=")) })
                return WindowsWarpSmokeIdentity(fields[0], fields[1]).also {
                    check(it.commitment() == binding) { "The client identity is not bound to this acceptance package" }
                }
            } finally {
                clear.fill(0)
                blob.fill(0)
            }
        }
    }
}

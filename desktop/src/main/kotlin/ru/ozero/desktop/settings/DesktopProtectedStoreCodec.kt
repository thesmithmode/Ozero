package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import ru.ozero.desktop.engines.urnetwork.UrnetworkDataProtector
import ru.ozero.desktop.engines.urnetwork.WindowsUserDataProtector

/** Wraps complete files so new profile fields are protected without a field allowlist. */
internal class DesktopProtectedStoreCodec(private val protector: UrnetworkDataProtector?) {
    fun isProtected(bytes: ByteArray): Boolean =
        bytes.size >= MAGIC.size && MAGIC.indices.all { bytes[it] == MAGIC[it] }

    /** The result is a separate array owned by the caller. */
    fun encode(bytes: ByteArray): ByteArray {
        if (isProtected(bytes)) return bytes.copyOf()
        val backend = protector ?: return bytes.copyOf()
        val encrypted = guarded { backend.protect(bytes) }
        return try {
            MAGIC + encrypted
        } finally {
            encrypted.fill(0)
        }
    }

    /** Existing protected data must never be treated as legacy plaintext. */
    fun decode(bytes: ByteArray): ByteArray {
        if (!isProtected(bytes)) return bytes.copyOf()
        val backend = protector ?: throw IOException("Protected desktop profile storage is unavailable")
        val encrypted = bytes.copyOfRange(MAGIC.size, bytes.size)
        return try {
            guarded { backend.unprotect(encrypted) }
        } finally {
            encrypted.fill(0)
        }
    }

    fun requireWritableOver(path: Path, replacement: ByteArray) {
        if (protector != null || isProtected(replacement) || Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Desktop profile storage path is not a regular file")
        }
        val prefix = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(MAGIC.size) }
        if (isProtected(prefix)) {
            throw IOException("Protected desktop profile storage is unavailable")
        }
    }

    val enabled: Boolean get() = protector != null

    private inline fun <T> guarded(operation: () -> T): T = try {
        operation()
    } catch (_: Exception) {
        throw IOException("Protected desktop profile storage is unavailable")
    } catch (_: LinkageError) {
        throw IOException("Protected desktop profile storage is unavailable")
    }

    companion object {
        private val MAGIC = "OZERO-DPAPI-1\u0000".toByteArray(Charsets.US_ASCII)
        const val OVERHEAD = 64 * 1024

        fun current(): DesktopProtectedStoreCodec = DesktopProtectedStoreCodec(
            if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
                WindowsUserDataProtector
            } else {
                null
            },
        )
    }
}

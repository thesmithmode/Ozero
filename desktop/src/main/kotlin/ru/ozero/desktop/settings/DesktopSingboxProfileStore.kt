package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CodingErrorAction
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile

/** Stores an explicitly saved local profile with the same private-file protection as other profiles. */
internal class DesktopSingboxProfileStore(
    file: Path = DesktopPaths.current.singboxProfile(),
    private val codec: DesktopProtectedStoreCodec = DesktopProtectedStoreCodec.current(),
) {
    private val path = file.toAbsolutePath().normalize()
    private val directory = path.parent ?: throw IllegalArgumentException("Profile file requires a parent")

    @Synchronized
    fun load(): SingboxDesktopProfile? {
        validateFile()
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null
        val stored = readStored() ?: return null
        val wasProtected = codec.isProtected(stored)
        val bytes = try {
            codec.decode(stored)
        } finally {
            stored.fill(0)
        }
        try {
            if (bytes.size > MAX_BYTES) throw IOException("Stored sing-box profile exceeds the size limit")
            val json = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
            val profile = try {
                SingboxDesktopProfile.parse(json)
            } catch (_: Exception) {
                throw IOException("Stored sing-box profile is invalid")
            }
            if (codec.enabled && !wasProtected) restore(bytes)
            return profile
        } finally {
            bytes.fill(0)
        }
    }

    @Synchronized
    fun save(profile: SingboxDesktopProfile?) {
        val bytes = profile?.sourceJson?.toByteArray(Charsets.UTF_8)
        try {
            restore(bytes)
        } finally {
            bytes?.fill(0)
        }
    }

    /** A bounded private snapshot permits rollback even when the JSON is damaged. */
    @Synchronized
    fun snapshot(): ByteArray? {
        val stored = readStored() ?: return null
        return try {
            codec.encode(stored).also {
                if (it.size > MAX_STORED_BYTES) throw IOException("Stored sing-box profile exceeds the size limit")
            }
        } finally {
            stored.fill(0)
        }
    }

    /** Restores only bytes obtained from the private store. The caller must erase them. */
    @Synchronized
    fun restore(bytes: ByteArray?) {
        validateFile()
        if (bytes == null) {
            Files.deleteIfExists(path)
            return
        }
        if (bytes.size > MAX_STORED_BYTES || (!codec.isProtected(bytes) && bytes.size > MAX_BYTES)) {
            throw IOException("Sing-box profile exceeds the size limit")
        }
        codec.requireWritableOver(path, bytes)
        val encoded = codec.encode(bytes)
        try {
            if (encoded.size > MAX_STORED_BYTES) throw IOException("Sing-box profile exceeds the size limit")
            writeStored(encoded)
        } finally {
            encoded.fill(0)
        }
    }

    private fun writeStored(bytes: ByteArray) {
        Files.createDirectories(directory)
        DesktopPrivateFiles.restrictOwnedDirectory(directory)
        val temporary = DesktopPrivateFiles.temporary(directory, ".ozero-singbox-", ".tmp")
        try {
            DesktopPrivateFiles.secureOwnedFile(temporary)
            FileChannel.open(temporary, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (failure: AtomicMoveNotSupportedException) {
                throw IOException("Filesystem does not support atomic sing-box profile replacement", failure)
            }
            DesktopPrivateFiles.requirePrivateOwnedFile(path)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun readStored(): ByteArray? {
        validateFile()
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null
        val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(MAX_STORED_BYTES + 1) }
        if (bytes.size > MAX_STORED_BYTES || (!codec.isProtected(bytes) && bytes.size > MAX_BYTES)) {
            bytes.fill(0)
            throw IOException("Stored sing-box profile exceeds the size limit")
        }
        return bytes
    }

    /** Compares the logical profile without putting plaintext into the rollback journal. */
    fun snapshotMatches(snapshot: ByteArray?, expected: ByteArray?): Boolean {
        if (snapshot == null || expected == null) return snapshot == null && expected == null
        val decoded = codec.decode(snapshot)
        return try {
            decoded.contentEquals(expected)
        } finally {
            decoded.fill(0)
        }
    }

    private fun validateFile() {
        if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IOException("Sing-box profile path is not a regular file")
        }
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) DesktopPrivateFiles.requirePrivateOwnedFile(path)
    }

    private companion object {
        const val MAX_BYTES = 2 * 1024 * 1024
        const val MAX_STORED_BYTES = MAX_BYTES + DesktopProtectedStoreCodec.OVERHEAD
    }
}

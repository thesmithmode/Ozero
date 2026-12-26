package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.WString
import java.io.IOException
import java.nio.file.Path
import java.security.MessageDigest

/** Hashes an exclusive read handle and rechecks its volume/file ID against the same path. */
internal object WindowsLockedClassifierFile {
    private const val GENERIC_READ = -2147483648
    private const val FILE_SHARE_READ = 1
    private const val OPEN_EXISTING = 3
    private const val OPEN_REPARSE_POINT = 0x00200000
    private const val FILE_ATTRIBUTE_REPARSE_POINT = 0x400
    private const val MAX_BYTES = 256L * 1024 * 1024
    private const val BUFFER_BYTES = 64 * 1024

    internal data class FileIdentity(
        val volume: Int,
        val indexHigh: Int,
        val indexLow: Int,
        val size: Long,
        val writeTime: Long,
    )

    fun matches(path: Path, expected: ByteArray): Boolean =
        matches(path, expected, JnaWindowsNetworkServiceNativeCalls()) {}

    internal fun matches(
        path: Path,
        expected: ByteArray,
        native: WindowsNetworkServiceNativeCalls,
        onLocked: () -> Unit,
    ): Boolean {
        require(path.isAbsolute && expected.size == 32)
        val first = open(path, native)
        try {
            val before = identity(first, native)
            require(before.size in 1..MAX_BYTES) { "Classifier image size is invalid" }
            onLocked()
            val digest = hash(first, before.size, native)
            val after = identity(first, native)
            if (before != after) return false
            val second = open(path, native)
            try {
                return identity(second, native) == before && MessageDigest.isEqual(expected, digest)
            } finally {
                close(second, native)
            }
        } finally {
            close(first, native)
        }
    }

    private fun open(path: Path, native: WindowsNetworkServiceNativeCalls): Pointer {
        val handle = native.kernelPointer(
            "CreateFileW",
            arrayOf(
                WString(path.toString()), GENERIC_READ, FILE_SHARE_READ, Pointer.NULL, OPEN_EXISTING,
                OPEN_REPARSE_POINT, Pointer.NULL,
            ),
        )
        if (handle == null || Pointer.nativeValue(handle) == -1L || Pointer.nativeValue(handle) == 0L) {
            throw IOException("Classifier image cannot be locked")
        }
        return handle
    }

    private fun identity(handle: Pointer, native: WindowsNetworkServiceNativeCalls): FileIdentity {
        val info = Memory(52).apply { clear() }
        if (native.kernelInt("GetFileInformationByHandle", arrayOf(handle, info)) == 0) {
            throw IOException("Classifier image identity is unavailable")
        }
        require(info.getInt(0) and FILE_ATTRIBUTE_REPARSE_POINT == 0) { "Classifier image is a reparse point" }
        val indexHigh = info.getInt(44)
        val indexLow = info.getInt(48)
        require(indexHigh != 0 || indexLow != 0) { "Classifier image file ID is unavailable" }
        val highSize = Integer.toUnsignedLong(info.getInt(32))
        val lowSize = Integer.toUnsignedLong(info.getInt(36))
        val size = (highSize shl 32) or lowSize
        val writeTime = Integer.toUnsignedLong(info.getInt(20)) or (info.getInt(24).toLong() shl 32)
        return FileIdentity(info.getInt(28), indexHigh, indexLow, size, writeTime)
    }

    private fun hash(handle: Pointer, expectedSize: Long, native: WindowsNetworkServiceNativeCalls): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = Memory(BUFFER_BYTES.toLong())
        val count = Memory(4)
        val bytes = ByteArray(BUFFER_BYTES)
        var total = 0L
        while (true) {
            count.clear()
            if (native.kernelInt("ReadFile", arrayOf(handle, buffer, BUFFER_BYTES, count, Pointer.NULL)) == 0) {
                throw IOException("Classifier image cannot be read")
            }
            val read = count.getInt(0)
            require(read in 0..BUFFER_BYTES) { "Classifier image read is invalid" }
            if (read == 0) break
            total += read
            require(total <= expectedSize && total <= MAX_BYTES) { "Classifier image changed while reading" }
            buffer.read(0, bytes, 0, read)
            digest.update(bytes, 0, read)
        }
        require(total == expectedSize) { "Classifier image size changed while reading" }
        return digest.digest()
    }

    private fun close(handle: Pointer, native: WindowsNetworkServiceNativeCalls) {
        if (native.kernelInt("CloseHandle", arrayOf(handle)) == 0) {
            throw IOException("Classifier image handle close failed")
        }
    }
}

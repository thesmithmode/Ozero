package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Path
import ru.ozero.desktop.vpn.windows.JnaWindowsLibrary
import ru.ozero.desktop.vpn.windows.WindowsLibraryCalls
import ru.ozero.desktop.vpn.windows.WindowsSystemLibraries

/** Creates new objects with SYSTEM ownership and inherited ACLs; existing objects are never changed. */
internal class WindowsSystemOwnedCreation(
    private val kernel: WindowsLibraryCalls = JnaWindowsLibrary(WindowsSystemLibraries.kernel32),
    private val advapi: WindowsLibraryCalls = JnaWindowsLibrary(WindowsSystemLibraries.advapi32),
) {
    fun createDirectory(path: Path) {
        withParent(path) {
            withAttributes { attributes ->
                if (kernel.int("CreateDirectoryW", WString(path.toString()), attributes) == 0) {
                    throw IOException("Could not create classifier directory")
                }
            }
        }
    }

    fun createFile(path: Path): OutputStream {
        val parent = lockParent(path)
        try {
            val file = withAttributes { attributes ->
                validHandle(
                    kernel.pointer(
                        "CreateFileW", WString(path.toString()), GENERIC_WRITE, 0, attributes,
                        CREATE_NEW, OPEN_REPARSE_POINT, Pointer.NULL,
                    ),
                    "Could not create classifier file",
                )
            }
            return object : OutputStream() {
                private var closed = false
                override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    check(!closed) { "Classifier file is closed" }
                    require(offset >= 0 && length >= 0 && offset <= bytes.size - length)
                    if (length == 0) return
                    val buffer = Memory(length.toLong())
                    buffer.write(0, bytes, offset, length)
                    val count = Memory(4)
                    var written = 0
                    while (written < length) {
                        count.clear()
                        if (kernel.int(
                                "WriteFile", file, buffer.share(written.toLong()), length - written,
                                count, Pointer.NULL,
                            ) == 0
                        ) {
                            throw IOException("Could not write classifier file")
                        }
                        val part = count.getInt(0)
                        if (part <= 0 || part > length - written) throw IOException("Invalid classifier file write")
                        written += part
                    }
                }
                override fun close() {
                    if (closed) return
                    closed = true
                    try {
                        closeHandle(file)
                    } finally {
                        closeHandle(parent)
                    }
                }
            }
        } catch (failure: Throwable) {
            try {
                closeHandle(parent)
            } catch (closeFailure: Throwable) {
                failure.addSuppressed(closeFailure)
            }
            throw failure
        }
    }

    private inline fun <T> withParent(path: Path, action: () -> T): T {
        val parent = lockParent(path)
        try {
            return action()
        } finally {
            closeHandle(parent)
        }
    }

    private fun lockParent(path: Path): Pointer {
        val parent = path.toAbsolutePath().normalize().parent ?: throw IOException("Classifier parent is unavailable")
        val handle = validHandle(
            kernel.pointer(
                "CreateFileW", WString(parent.toString()), GENERIC_READ, SHARE_READ_WRITE, Pointer.NULL,
                OPEN_EXISTING, BACKUP_SEMANTICS or OPEN_REPARSE_POINT, Pointer.NULL,
            ),
            "Could not lock classifier parent",
        )
        try {
            val info = Memory(52).apply { clear() }
            if (kernel.int("GetFileInformationByHandle", handle, info) == 0 ||
                info.getInt(0) and (FILE_ATTRIBUTE_DIRECTORY or FILE_ATTRIBUTE_REPARSE_POINT) !=
                FILE_ATTRIBUTE_DIRECTORY
            ) {
                throw IOException("Classifier parent is invalid")
            }
            return handle
        } catch (failure: Throwable) {
            try {
                closeHandle(handle)
            } catch (closeFailure: Throwable) {
                failure.addSuppressed(closeFailure)
            }
            throw failure
        }
    }

    private inline fun <T> withAttributes(action: (Pointer) -> T): T {
        val descriptorOut = Memory(Native.POINTER_SIZE.toLong()).apply { clear() }
        if (advapi.int(
                "ConvertStringSecurityDescriptorToSecurityDescriptorW", WString("O:SY"), 1, descriptorOut, Pointer.NULL,
            ) == 0
        ) {
            throw IOException("Could not create classifier security descriptor")
        }
        val descriptor = descriptorOut.getPointer(0)
            ?: throw IOException("Classifier security descriptor is unavailable")
        try {
            val layout = WindowsProcessLayout(Native.POINTER_SIZE)
            val attributes = Memory(layout.securitySize).apply {
                clear()
                setInt(0, layout.securitySize.toInt())
                setPointer(layout.descriptorOffset, descriptor)
            }
            return action(attributes)
        } finally {
            kernel.pointer("LocalFree", descriptor)
        }
    }

    private fun validHandle(handle: Pointer?, message: String): Pointer {
        if (handle == null || Pointer.nativeValue(handle) == 0L || Pointer.nativeValue(handle) == -1L) {
            throw IOException(message)
        }
        return handle
    }

    private fun closeHandle(handle: Pointer) {
        if (kernel.int("CloseHandle", handle) == 0) throw IOException("Could not close classifier handle")
    }

    private companion object {
        const val GENERIC_READ = Int.MIN_VALUE
        const val GENERIC_WRITE = 0x40000000
        const val SHARE_READ_WRITE = 3
        const val CREATE_NEW = 1
        const val OPEN_EXISTING = 3
        const val BACKUP_SEMANTICS = 0x02000000
        const val OPEN_REPARSE_POINT = 0x00200000
        const val FILE_ATTRIBUTE_DIRECTORY = 0x10
        const val FILE_ATTRIBUTE_REPARSE_POINT = 0x400
    }
}

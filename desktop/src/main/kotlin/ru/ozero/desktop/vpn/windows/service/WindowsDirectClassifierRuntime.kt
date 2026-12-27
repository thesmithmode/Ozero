package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID

internal class WindowsDirectRuntimeStartFailure(val retained: AutoCloseable, cause: Throwable) :
    IOException("Protected classifier runtime cleanup is incomplete", cause)

internal class WindowsStagedClassifierRuntime(
    val executable: Path,
    val directory: Path,
    private val remove: () -> Unit,
) : AutoCloseable {
    private var closed = false

    @Synchronized
    override fun close() {
        if (closed) return
        remove()
        closed = true
    }
}

/** Stages only bundled classifier files into a service-created, read-only-to-user directory. */
internal class WindowsDirectClassifierRuntimeStager(
    private val prepareRoot: () -> Path,
    private val createDirectory: (Path) -> Unit = { Files.createDirectory(it) },
    private val createFile: (Path) -> OutputStream = {
        Files.newOutputStream(it, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
    },
    private val protectSession: (Path, String) -> Unit,
    private val verifyDirectory: (Path) -> Unit,
    private val openResource: (String) -> InputStream,
    private val verifyFile: (Path, ByteArray) -> Boolean,
    private val deleteTree: (Path) -> Unit,
    private val runtimeInUse: (Path) -> Boolean = ::classifierRuntimeInUse,
    private val existingRoot: () -> Path? = { prepareRoot() },
) {
    /** Never terminates an unregistered process after a service restart. */
    fun recover() {
        val root = existingRoot()?.toAbsolutePath()?.normalize() ?: return
        Files.newDirectoryStream(root).use { entries ->
            entries.forEach { directory ->
                val name = directory.fileName.toString()
                require(runCatching { UUID.fromString(name).toString() == name }.getOrDefault(false)) {
                    "Unexpected protected classifier runtime entry"
                }
                verifyDirectory(directory)
                check(!runtimeInUse(directory.resolve("sing-box.exe"))) { "Classifier runtime remains in use" }
                deleteTree(directory)
            }
        }
    }

    fun stage(caller: WindowsPipeCaller, id: UUID): WindowsStagedClassifierRuntime {
        caller.requireInteractiveLocal()
        val root = prepareRoot().toAbsolutePath().normalize()
        val directory = root.resolve(id.toString())
        require(directory.parent == root) { "Classifier runtime path escaped its root" }
        createDirectory(directory)
        val staged = WindowsStagedClassifierRuntime(directory.resolve("sing-box.exe"), directory) {
            deleteTree(directory)
        }
        try {
            protectSession(directory, caller.userSid)
            verifyDirectory(directory)
            copyBundled("/native/singbox/windows-x86_64/sing-box.exe", staged.executable)
            copyBundled("/native/singbox/windows-x86_64/libcronet.dll", directory.resolve("libcronet.dll"))
            verifyDirectory(directory)
            return staged
        } catch (failure: Throwable) {
            try {
                staged.close()
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
                throw WindowsDirectRuntimeStartFailure(staged, failure)
            }
            throw failure
        }
    }

    private fun copyBundled(resource: String, path: Path) {
        val digest = MessageDigest.getInstance("SHA-256")
        val size = openResource(resource).use { input ->
            createFile(path).use { output ->
                copyAndDigest(input, output, digest)
            }
        }
        require(size > 0) { "Bundled classifier runtime is empty" }
        check(verifyFile(path, digest.digest())) { "Protected classifier runtime could not be verified" }
    }

    private fun copyAndDigest(input: InputStream, output: java.io.OutputStream, digest: MessageDigest): Long {
        val buffer = ByteArray(64 * 1024)
        var size = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            size += count
            require(size <= MAX_RESOURCE_BYTES) { "Bundled classifier runtime is too large" }
            digest.update(buffer, 0, count)
            output.write(buffer, 0, count)
        }
        return size
    }

    private companion object {
        const val MAX_RESOURCE_BYTES = 256L * 1024 * 1024
    }
}

package ru.ozero.desktop.engines.byedpi

import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.Comparator
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A ByeDPI proxy engine backed by the CIADPI binary and MIT license bundled in the JAR.
 * The extracted runtime lives in a private temporary directory until [close] stops the
 * process and removes that directory.
 */
class BundledByeDpiRuntime(
    startupTimeoutMillis: Long = DEFAULT_STARTUP_TIMEOUT_MILLIS,
    shutdownTimeoutMillis: Long = DEFAULT_SHUTDOWN_TIMEOUT_MILLIS,
    classLoader: ClassLoader = BundledByeDpiRuntime::class.java.classLoader
        ?: ClassLoader.getSystemClassLoader(),
) : DesktopProxyEngine, AutoCloseable {
    private val workspace: RuntimeWorkspace
    private val engine: ByeDpiDesktopEngine
    private var closed = false

    override val id: String = "byedpi"
    val executable: Path
        get() = workspace.executable
    val licenseFile: Path
        get() = workspace.licenseFile

    /** Reports whether this runtime can safely be used by the desktop full-tunnel engine. */
    fun availability(): ByeDpiDesktopCapabilities = ByeDpiDesktopSupport.currentCapabilities()

    init {
        val extracted = RuntimeWorkspace.extract(classLoader)
        try {
            workspace = extracted
            engine = ByeDpiDesktopEngine(
                executable = extracted.executable,
                startupTimeoutMillis = startupTimeoutMillis,
                shutdownTimeoutMillis = shutdownTimeoutMillis,
            )
        } catch (failure: Throwable) {
            runCatching { extracted.close() }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    /** Starts the bundled process and returns its verified local SOCKS5 session. */
    @Synchronized
    override fun start(configJson: String): ProxyEngineSession {
        check(!closed) { "Bundled ByeDPI runtime is closed" }
        return engine.start(configJson)
    }

    fun state(): ByeDpiDesktopEngine.State = engine.state()

    companion object {
        private const val DEFAULT_STARTUP_TIMEOUT_MILLIS = 5_000L
        private const val DEFAULT_SHUTDOWN_TIMEOUT_MILLIS = 1_500L

        /** Allows a registry to inspect support before extracting the bundled executable. */
        @JvmStatic
        fun currentAvailability(): ByeDpiDesktopCapabilities = ByeDpiDesktopSupport.currentCapabilities()

        /** Check the exact runtime platform before reserving or extracting a chain. */
        internal fun preflightAvailability(): ByeDpiDesktopCapabilities {
            RuntimeWorkspace.requirePlatform()
            return currentAvailability()
        }
    }

    /** Stops the proxy before deleting the extracted executable and license. */
    @Synchronized
    override fun close() {
        if (closed) return
        engine.close()
        workspace.close()
        closed = true
    }

    private class RuntimeWorkspace private constructor(
        val directory: Path,
        val executable: Path,
        val licenseFile: Path,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try {
                deleteTree(directory)
            } catch (failure: Exception) {
                closed.set(false)
                throw IllegalStateException("Could not clean up the bundled ByeDPI runtime", failure)
            }
        }

        companion object {
            private const val RESOURCE_ROOT = "native/byedpi"
            private const val LINUX_RESOURCE_DIRECTORY = "linux-x86_64"
            private const val WINDOWS_RESOURCE_DIRECTORY = "windows-x86_64"
            private const val LINUX_EXECUTABLE_NAME = "ciadpi"
            private const val WINDOWS_EXECUTABLE_NAME = "ciadpi.exe"
            private const val LICENSE_NAME = "LICENSE"
            private const val TEMP_DIRECTORY_PREFIX = "ozero-byedpi-runtime-"
            private const val COPY_BUFFER_SIZE = 16 * 1024
            private const val MAX_EXECUTABLE_BYTES = 16L * 1024 * 1024
            private const val MAX_LICENSE_BYTES = 1024L * 1024
            private val DIRECTORY_PERMISSIONS = setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            )
            private val EXECUTABLE_PERMISSIONS = DIRECTORY_PERMISSIONS
            private val LICENSE_PERMISSIONS = setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
            )

            fun extract(classLoader: ClassLoader): RuntimeWorkspace {
                val platform = currentPlatform()
                val directory = createPrivateDirectory(platform.linux)
                try {
                    val executable = directory.resolve(platform.executableName)
                    val licenseFile = directory.resolve(LICENSE_NAME)
                    copyResource(
                        classLoader = classLoader,
                        resourceName = platform.executableResource,
                        destination = executable,
                        maximumSize = MAX_EXECUTABLE_BYTES,
                        executable = true,
                        linux = platform.linux,
                    )
                    copyResource(
                        classLoader = classLoader,
                        resourceName = platform.licenseResource,
                        destination = licenseFile,
                        maximumSize = MAX_LICENSE_BYTES,
                        executable = false,
                        linux = platform.linux,
                    )
                    return RuntimeWorkspace(directory, executable, licenseFile)
                } catch (failure: Throwable) {
                    runCatching { deleteTree(directory) }.onFailure(failure::addSuppressed)
                    throw failure
                }
            }

            fun requirePlatform() {
                currentPlatform()
            }

            private fun currentPlatform(): Platform {
                val osName = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
                val linux = osName.contains("linux")
                val windows = osName.contains("windows")
                require(linux || windows) { "Bundled ByeDPI supports Linux and Windows only" }
                val architecture = System.getProperty("os.arch").orEmpty().lowercase(Locale.ROOT)
                require(architecture == "x86_64" || architecture == "amd64") {
                    "Bundled ByeDPI supports x86_64 only"
                }
                val osDirectory = if (windows) WINDOWS_RESOURCE_DIRECTORY else LINUX_RESOURCE_DIRECTORY
                val executableName = if (windows) WINDOWS_EXECUTABLE_NAME else LINUX_EXECUTABLE_NAME
                return Platform(
                    linux = linux,
                    executableName = executableName,
                    executableResource = "$RESOURCE_ROOT/$osDirectory/$executableName",
                    licenseResource = "$RESOURCE_ROOT/$osDirectory/$LICENSE_NAME",
                )
            }

            private fun createPrivateDirectory(linux: Boolean): Path {
                if (!linux) return Files.createTempDirectory(TEMP_DIRECTORY_PREFIX)
                val directory = Files.createTempDirectory(
                    TEMP_DIRECTORY_PREFIX,
                    PosixFilePermissions.asFileAttribute(DIRECTORY_PERMISSIONS),
                )
                try {
                    Files.setPosixFilePermissions(directory, DIRECTORY_PERMISSIONS)
                    return directory
                } catch (failure: Throwable) {
                    runCatching { deleteTree(directory) }.onFailure(failure::addSuppressed)
                    throw failure
                }
            }

            private fun copyResource(
                classLoader: ClassLoader,
                resourceName: String,
                destination: Path,
                maximumSize: Long,
                executable: Boolean,
                linux: Boolean,
            ) {
                val input = classLoader.getResourceAsStream(resourceName)
                    ?: throw IllegalStateException("Bundled ByeDPI resource is missing")
                input.use { source ->
                    createPrivateFile(destination, executable, linux)
                    Files.newOutputStream(destination).use { output ->
                        val buffer = ByteArray(COPY_BUFFER_SIZE)
                        var byteCount = 0L
                        while (true) {
                            val count = source.read(buffer)
                            if (count < 0) break
                            if (count == 0) continue
                            byteCount += count
                            require(byteCount <= maximumSize) {
                                "Bundled ByeDPI resource exceeds the allowed size"
                            }
                            output.write(buffer, 0, count)
                        }
                    }
                }

                val size = Files.size(destination)
                require(size in 1L..maximumSize) { "Bundled ByeDPI resource is empty or too large" }
                require(Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)) {
                    "Bundled ByeDPI resource is not a regular file"
                }
            }

            private fun createPrivateFile(path: Path, executable: Boolean, linux: Boolean) {
                if (!linux) {
                    Files.createFile(path)
                    return
                }
                val permissions = if (executable) EXECUTABLE_PERMISSIONS else LICENSE_PERMISSIONS
                val attributes: FileAttribute<Set<PosixFilePermission>> =
                    PosixFilePermissions.asFileAttribute(permissions)
                Files.createFile(path, attributes)
                Files.setPosixFilePermissions(path, permissions)
            }

            private fun deleteTree(directory: Path) {
                if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return
                Files.walk(directory).use { paths ->
                    paths.sorted(Comparator.reverseOrder<Path>()).forEach { Files.deleteIfExists(it) }
                }
            }
        }

        private data class Platform(
            val linux: Boolean,
            val executableName: String,
            val executableResource: String,
            val licenseResource: String,
        )
    }
}

package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Comparator
import java.util.Locale
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopExecutableWorkspace
import ru.ozero.desktop.settings.DesktopPrivateFiles
import ru.ozero.desktop.settings.parentBoundCommand
import ru.ozero.desktop.settings.startParentBoundProcess
import ru.ozero.desktop.vpn.core.DesktopLoopbackOnlyProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.core.SocksCredentials

/**
 * Stages the packaged gfVPN v2 runtimes (Xray-core, hysteria2, and the shared sing-box binary used for
 * WARP/WireGuard keys) into a private directory on first use and creates the engine over them.
 */
class GfVpnV2Runtime internal constructor(
    private val resourceOpener: (String) -> InputStream?,
    private val createWorkspace: () -> Path,
    private val osName: String = System.getProperty("os.name").orEmpty(),
    private val architecture: String = System.getProperty("os.arch").orEmpty(),
    private val maxRuntimeBytes: Long = MAX_RUNTIME_BYTES,
) {
    private val osFamily = when {
        osName.lowercase(Locale.ROOT).startsWith("linux") -> "linux"
        osName.lowercase(Locale.ROOT).startsWith("windows") -> "windows"
        else -> null
    }
    private val platformSupported = osFamily != null && architecture.lowercase(Locale.ROOT) in X64_ARCHITECTURES

    private val availableKinds: Set<GfVpnRuntimeKind> by lazy {
        if (!platformSupported) emptySet() else GfVpnRuntimeKind.entries.filterTo(mutableSetOf(), ::readRuntimePresence)
    }

    /** At least one usable packaged transport, not only a matching OS and architecture. */
    val supported: Boolean get() = availableKinds.isNotEmpty()

    internal fun unavailableReason(): String = if (platformSupported) MISSING_RUNTIME_MESSAGE else UNSUPPORTED_MESSAGE

    /** Checks packaged resources without extracting files or starting processes. */
    internal fun hasRuntime(kind: GfVpnRuntimeKind): Boolean = kind in availableKinds

    private fun readRuntimePresence(kind: GfVpnRuntimeKind): Boolean {
        val resource = resourceFor(kind).first
        return try {
            resourceOpener(resource)?.use { it.read() != -1 } == true
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    fun createEngine(
        ipv4Hosts: Map<String, List<String>>? = null,
        ipv6Enabled: Boolean = ipv4Hosts == null,
        processStarter: (ProcessBuilder) -> Process = ::startParentBound,
        trafficProbe: ((Int, SocksCredentials) -> Boolean)? = null,
    ): StagedGfVpnV2Engine {
        if (!platformSupported) throw UnsupportedOperationException(UNSUPPORTED_MESSAGE)
        check(supported) { MISSING_RUNTIME_MESSAGE }
        val workspace = createWorkspace()
        return cleanupGfVpnOnFailure({ removeWorkspace(workspace) }) {
            val staged = mutableMapOf<GfVpnRuntimeKind, Path?>()
            val binaries: (GfVpnRuntimeKind) -> Path? = { kind ->
                synchronized(staged) { staged.getOrPut(kind) { stage(kind, workspace) } }
            }
            val engine = GfVpnV2Engine(
                binaries, workspace.resolve("sessions"), ipv4Hosts = ipv4Hosts, ipv6Enabled = ipv6Enabled,
                processStarter = processStarter,
                trafficProbe = trafficProbe,
            )
            StagedGfVpnV2Engine(engine, workspace)
        }
    }

    private fun stage(kind: GfVpnRuntimeKind, workspace: Path): Path? {
        val (resource, name) = resourceFor(kind)
        val target = workspace.resolve(name)
        val input = resourceOpener(resource) ?: return null
        stageResource(input, target, executable = true)
        try {
            if (kind == GfVpnRuntimeKind.SINGBOX) {
                val library = libraryForCurrentPlatform()
                resourceOpener(library.first)?.let { libraryInput ->
                    stageResource(libraryInput, workspace.resolve(library.second), executable = false)
                }
            }
        } catch (failure: Exception) {
            rollbackStagedPath(target, failure)
            throw failure
        }
        return target
    }

    private fun stageResource(input: InputStream, target: Path, executable: Boolean) {
        var created = false
        try {
            input.use { source ->
                DesktopPrivateFiles.create(target)
                created = true
                DesktopPrivateFiles.secureOwnedFile(target)
                Files.newOutputStream(target).use { output -> copyBounded(source, output) }
            }
            if (executable && "posix" in target.fileSystem.supportedFileAttributeViews()) {
                Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rwx------"))
            }
        } catch (failure: Exception) {
            if (created) rollbackStagedPath(target, failure)
            throw failure
        }
    }

    internal fun stageForTesting(kind: GfVpnRuntimeKind, workspace: Path): Path? = stage(kind, workspace)

    private fun resourceFor(kind: GfVpnRuntimeKind): Pair<String, String> {
        checkNotNull(osFamily)
        return RESOURCES.getValue(osFamily).getValue(kind)
    }

    internal fun libraryForCurrentPlatform(): Pair<String, String> {
        val platform = checkNotNull(osFamily)
        return if (platform == "windows") {
            "/native/singbox/windows-x86_64/libcronet.dll" to "libcronet.dll"
        } else {
            "/native/singbox/linux-x86_64/libcronet.so" to "libcronet.so"
        }
    }

    private fun copyBounded(source: InputStream, output: java.io.OutputStream) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        var count = source.read(buffer)
        while (count >= 0) {
            total += count
            if (total > maxRuntimeBytes) throw IOException("Runtime gfVPN превышает допустимый размер")
            output.write(buffer, 0, count)
            count = source.read(buffer)
        }
        if (total == 0L) throw IOException("Runtime gfVPN в пакете пуст")
    }

    companion object {
        const val MAX_RUNTIME_BYTES: Long = 256L * 1024 * 1024
        const val UNSUPPORTED_MESSAGE: String = "gfVPN v2 на ПК доступен только в Linux x64 и Windows x64"
        const val MISSING_RUNTIME_MESSAGE: String = "Runtime gfVPN отсутствует в пакете или недоступен."
        private val X64_ARCHITECTURES = setOf("amd64", "x86_64", "x64")
        private val RESOURCES = mapOf(
            "linux" to mapOf(
                GfVpnRuntimeKind.XRAY to ("/native/gfvpn/linux-x86_64/xray" to "xray"),
                GfVpnRuntimeKind.HYSTERIA to ("/native/gfvpn/linux-x86_64/hysteria" to "hysteria"),
                GfVpnRuntimeKind.SINGBOX to ("/native/singbox/linux-x86_64/sing-box" to "sing-box"),
            ),
            "windows" to mapOf(
                GfVpnRuntimeKind.XRAY to ("/native/gfvpn/windows-x86_64/xray.exe" to "xray.exe"),
                GfVpnRuntimeKind.HYSTERIA to ("/native/gfvpn/windows-x86_64/hysteria.exe" to "hysteria.exe"),
                GfVpnRuntimeKind.SINGBOX to ("/native/singbox/windows-x86_64/sing-box.exe" to "sing-box.exe"),
            ),
        )

        private var cachedBundledRuntime: GfVpnV2Runtime? = null

        /** Cache packaged resource admission only for the current explicit host identity. */
        @Synchronized
        fun bundled(): GfVpnV2Runtime {
            val osName = System.getProperty("os.name").orEmpty()
            val architecture = System.getProperty("os.arch").orEmpty()
            cachedBundledRuntime?.let {
                if (it.osName == osName && it.architecture == architecture) return it
            }
            return GfVpnV2Runtime(
                resourceOpener = { GfVpnV2Runtime::class.java.getResourceAsStream(it) },
                createWorkspace = { createWorkspace(DesktopPaths.current.runtimeCache()) },
                osName = osName,
                architecture = architecture,
            ).also { cachedBundledRuntime = it }
        }

        internal fun createWorkspace(root: Path): Path = if (
            System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
        ) {
            DesktopExecutableWorkspace.create("ozero-gfvpn-", linux = false)
                .let(::secureNewGfVpnDirectory)
        } else {
            DesktopExecutableWorkspace.createInCache(root, "ozero-gfvpn-")
        }

        /** Launches a runtime so it receives SIGTERM if the desktop JVM dies. */
        fun startParentBound(builder: ProcessBuilder): Process =
            startParentBoundProcess(builder.command(parentBoundCommand(builder.command())))
    }
}

internal inline fun <T> cleanupGfVpnOnFailure(cleanup: () -> Unit, block: () -> T): T = try {
    block()
} catch (failure: Throwable) {
    cleanupGfVpnAfterFailure(cleanup, failure)
    throw failure
}

private inline fun cleanupGfVpnAfterFailure(cleanup: () -> Unit, failure: Throwable) {
    try {
        cleanup()
    } catch (cleanupFailure: Throwable) {
        if (failure !== cleanupFailure) failure.addSuppressed(cleanupFailure)
    }
}

/** gfVPN v2 engine that owns its staged runtimes; closing it removes them. */
class StagedGfVpnV2Engine internal constructor(
    val engine: GfVpnV2Engine,
    private val workspace: Path,
) : DesktopLoopbackOnlyProxyEngine, AutoCloseable {
    override val id: String get() = engine.id

    override fun start(configJson: String): ProxyEngineSession = engine.start(configJson)

    override fun close() {
        engine.closeOwnedProcess()
        removeWorkspace(workspace)
    }
}

private fun removeWorkspace(workspace: Path) {
    if (!Files.exists(workspace)) return
    Files.walk(workspace).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
}

/** Keep runtime directories private before creating configs or executables inside them. */
internal fun secureGfVpnDirectory(directory: Path) {
    DesktopPrivateFiles.restrictOwnedDirectory(directory)
    if ("posix" !in directory.fileSystem.supportedFileAttributeViews()) {
        val view = Files.getFileAttributeView(
            directory,
            java.nio.file.attribute.AclFileAttributeView::class.java,
            java.nio.file.LinkOption.NOFOLLOW_LINKS,
        ) ?: throw IOException("Private gfVPN directory ACL is unavailable")
        val owner = Files.getOwner(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        val ownerEntry = java.nio.file.attribute.AclEntry.newBuilder()
            .setType(java.nio.file.attribute.AclEntryType.ALLOW)
            .setPrincipal(owner)
            .setPermissions(java.util.EnumSet.allOf(java.nio.file.attribute.AclEntryPermission::class.java))
            .setFlags(
                java.nio.file.attribute.AclEntryFlag.FILE_INHERIT,
                java.nio.file.attribute.AclEntryFlag.DIRECTORY_INHERIT,
            )
            .build()
        view.setAcl(listOf(ownerEntry))
        if (view.acl.any { it.type() == java.nio.file.attribute.AclEntryType.ALLOW && it.principal() != owner }) {
            throw IOException("Private gfVPN directory ACL grants access to other principals")
        }
    }
}

/** Roll back a freshly created directory when its privacy cannot be established. */
internal fun secureNewGfVpnDirectory(directory: Path): Path = try {
    secureGfVpnDirectory(directory)
    directory
} catch (failure: Exception) {
    rollbackStagedPath(directory, failure)
    throw failure
}

private fun rollbackStagedPath(target: Path, failure: Exception) {
    try {
        Files.deleteIfExists(target)
    } catch (cleanup: Exception) {
        failure.addSuppressed(cleanup)
    }
}

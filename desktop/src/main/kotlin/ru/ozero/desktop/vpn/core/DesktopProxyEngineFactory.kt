package ru.ozero.desktop.vpn.core

import java.io.InputStream
import java.io.OutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.Comparator
import java.util.EnumSet
import java.util.Locale
import org.json.JSONObject
import ru.ozero.desktop.engines.masque.DesktopMasqueAdapter
import ru.ozero.desktop.engines.masque.MasqueProfile
import ru.ozero.desktop.engines.masterdns.MasterDnsDesktopAdapter
import ru.ozero.desktop.engines.opera.OperaDesktopEngine
import ru.ozero.desktop.engines.opera.OperaDesktopRegion
import ru.ozero.desktop.engines.opera.OperaDesktopServer
import ru.ozero.desktop.engines.opera.OperaDesktopServerCatalog
import ru.ozero.desktop.engines.opera.OperaCatalogCleanupTimeoutException

/** Creates supported proxy adapters from the verified runtimes staged into desktop packages. */
object DesktopProxyEngineFactory {
    const val MASQUE_ID = "MASQUE"
    const val MASTER_DNS_ID = "masterdns"
    const val OPERA_ID = "OPERA"

    private const val MAX_RUNTIME_BYTES = 256L * 1024 * 1024

    fun supportedEngineIds(): Set<String> = setOf(MASQUE_ID, MASTER_DNS_ID, OPERA_ID)

    /** Lists Opera servers from the same pinned runtime used by the desktop engine. */
    suspend fun listOperaServers(region: OperaDesktopRegion): List<OperaDesktopServer> {
        val target = target(OPERA_ID)
        val workspace = createPrivateDirectory()
        var retainWorkspaceForActiveRuntime = false
        try {
            val binary = workspace.resolve(target.fileName)
            copyResource(target.resource, binary)
            setPermissions(binary, PRIVATE_EXECUTABLE_PERMISSIONS)
            return OperaDesktopServerCatalog(binary.toFile(), workspace.resolve("catalog").toFile()).list(region)
        } catch (failure: OperaCatalogCleanupTimeoutException) {
            retainWorkspaceForActiveRuntime = failure.runtimeMayStillBeActive
            throw failure
        } finally {
            if (!retainWorkspaceForActiveRuntime) deleteTree(workspace)
        }
    }

    /** Registration is only permitted after the desktop user explicitly accepts Cloudflare terms. */
    fun registerMasque(acceptedTerms: Boolean): MasqueProfile {
        require(acceptedTerms) { "Cloudflare terms must be accepted explicitly" }
        val target = target(MASQUE_ID)
        val workspace = createPrivateDirectory()
        try {
            val binary = workspace.resolve(target.fileName)
            copyResource(target.resource, binary)
            setPermissions(binary, PRIVATE_EXECUTABLE_PERMISSIONS)
            return DesktopMasqueAdapter(binary, workspace.resolve("masque-registration")).register(acceptedTerms)
        } finally {
            deleteTree(workspace)
        }
    }

    /**
     * Extracts the selected pinned runtime into a private per-session directory and returns
     * an owner that deletes it after the shared tunnel lifecycle has stopped the engine.
     */
    fun create(engineId: String): DesktopProxyEngine {
        require(engineId in supportedEngineIds()) { "Unsupported desktop proxy engine" }
        val target = target(engineId)
        val workspace = createPrivateDirectory()
        try {
            val binary = workspace.resolve(target.fileName)
            copyResource(target.resource, binary)
            setPermissions(binary, PRIVATE_EXECUTABLE_PERMISSIONS)
            target.readyHook?.let { hook ->
                val hookPath = workspace.resolve(hook.fileName)
                copyResource(hook.resource, hookPath)
                setPermissions(hookPath, PRIVATE_EXECUTABLE_PERMISSIONS)
            }
            val delegate = when (engineId) {
                MASQUE_ID -> DesktopMasqueAdapter(binary, workspace.resolve("masque-data"))
                MASTER_DNS_ID -> MasterDnsDesktopAdapter(binary, workspace.resolve("masterdns-data"))
                OPERA_ID -> OperaDesktopEngine(binary, workspace.resolve("opera-data"))
                else -> error("Unsupported desktop proxy engine")
            }
            return ManagedDesktopProxyEngine(engineId, delegate, workspace, binary)
        } catch (failure: Throwable) {
            runCatching { deleteTree(workspace) }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    private fun target(engineId: String): RuntimeTarget {
        val os = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
        val arch = System.getProperty("os.arch").orEmpty().lowercase(Locale.ROOT)
        require(arch in setOf("amd64", "x86_64", "x64")) {
            "Desktop proxy runtimes are available on x64 only."
        }
        val platform = when {
            os.startsWith("windows") -> "windows-x86_64"
            os.startsWith("linux") -> "linux-x86_64"
            else -> throw UnsupportedOperationException("Desktop proxy runtimes support Windows and Linux only.")
        }
        val fileName = when (engineId) {
            MASQUE_ID -> if (platform.startsWith("windows")) "usque.exe" else "usque"
            MASTER_DNS_ID -> if (platform.startsWith("windows")) "masterdnsvpn-client.exe" else "masterdnsvpn-client"
            OPERA_ID -> if (platform.startsWith("windows")) "opera-proxy.exe" else "opera-proxy"
            else -> error("Unsupported desktop proxy engine")
        }
        val readyHook = if (engineId == MASQUE_ID) {
            val hookFileName = if (platform.startsWith("windows")) "ozero-masque-ready.exe" else "ozero-masque-ready"
            RuntimeTargetHook("/native/masque/$platform/$hookFileName", hookFileName)
        } else {
            null
        }
        return RuntimeTarget("/native/${engineFolder(engineId)}/$platform/$fileName", fileName, readyHook)
    }

    private fun engineFolder(engineId: String): String = when (engineId) {
        MASQUE_ID -> "masque"
        MASTER_DNS_ID -> "masterdns"
        OPERA_ID -> "opera"
        else -> error("Unsupported desktop proxy engine")
    }

    private fun createPrivateDirectory(): Path {
        val permissions = PosixFilePermissions.asFileAttribute(PRIVATE_DIRECTORY_PERMISSIONS)
        return try {
            Files.createTempDirectory("ozero-desktop-proxy-", permissions)
        } catch (_: UnsupportedOperationException) {
            Files.createTempDirectory("ozero-desktop-proxy-")
        }
    }

    private fun copyResource(resource: String, destination: Path) {
        val source = DesktopProxyEngineFactory::class.java.getResourceAsStream(resource)
            ?: throw IOException("A required desktop proxy runtime is missing from the package.")
        source.use { input -> Files.newOutputStream(destination).use { output -> copyRuntime(input, output) } }
    }

    private fun copyRuntime(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > MAX_RUNTIME_BYTES) throw IOException("A desktop proxy runtime exceeds the size limit.")
            output.write(buffer, 0, count)
        }
        if (total == 0L) throw IOException("A required desktop proxy runtime is empty.")
    }

    private fun setPermissions(path: Path, permissions: Set<PosixFilePermission>) {
        try {
            Files.setPosixFilePermissions(path, permissions)
        } catch (_: UnsupportedOperationException) {
            // Windows applies inherited user-only ACLs from the private temp directory.
        }
    }

    private fun deleteTree(root: Path) {
        if (!Files.exists(root)) return
        Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }

    private data class RuntimeTarget(
        val resource: String,
        val fileName: String,
        val readyHook: RuntimeTargetHook? = null,
    )

    private data class RuntimeTargetHook(val resource: String, val fileName: String)

    private class ManagedDesktopProxyEngine(
        private val engineId: String,
        private val delegate: DesktopLoopbackOnlyProxyEngine,
        private val workspace: Path,
        private val runtimeBinary: Path,
    ) : DesktopLoopbackOnlyProxyEngine, AutoCloseable {
        override val id: String get() = delegate.id

        override fun start(configJson: String): ProxyEngineSession {
            if (engineId != DesktopProxyEngineFactory.MASTER_DNS_ID) return delegate.start(configJson)
            val config = JSONObject(configJson)
            require(config.keys().asSequence().toSet() == DesktopProxyEngineFactory.MASTER_DNS_CONFIG_FIELDS) {
                "Invalid desktop MasterDNS config fields"
            }
            require(
                config.opt("configToml") is String &&
                    config.opt("resolvers") is org.json.JSONArray &&
                    config.opt("socksPort") is Number
            ) { "Invalid desktop MasterDNS config values" }
            return delegate.start(config.put("executable", runtimeBinary.toAbsolutePath().toString()).toString())
        }

        override fun close() {
            var failure: Throwable? = null
            try {
                (delegate as? AutoCloseable)?.close()
            } catch (closeFailure: Throwable) {
                failure = closeFailure
            }
            try {
                deleteTree(workspace)
            } catch (cleanupFailure: Throwable) {
                if (failure == null) failure = cleanupFailure else failure?.addSuppressed(cleanupFailure)
            }
            failure?.let { throw it }
        }
    }

    private val PRIVATE_DIRECTORY_PERMISSIONS = EnumSet.of(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE,
    )
    private val PRIVATE_EXECUTABLE_PERMISSIONS = EnumSet.of(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE,
    )
    private val MASTER_DNS_CONFIG_FIELDS = setOf("configToml", "resolvers", "socksPort")
}

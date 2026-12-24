package ru.ozero.desktop.vpn.core

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.Comparator
import java.util.EnumSet
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.ozero.desktop.engines.masque.DesktopMasqueAdapter
import ru.ozero.desktop.engines.masque.MasqueProfile
import ru.ozero.desktop.engines.opera.OperaDesktopEngine
import ru.ozero.desktop.engines.opera.OperaDesktopRegion
import ru.ozero.desktop.engines.opera.OperaDesktopServer
import ru.ozero.desktop.engines.opera.OperaDesktopServerCatalog

/** Public singleton API backed by production runtime and filesystem dependencies. */
object DesktopProxyEngineFactory {
    const val MASQUE_ID = "MASQUE"
    const val OPERA_ID = "OPERA"

    private val implementation = DesktopProxyEngineFactoryImplementation(
        resourceOpener = { resource -> DesktopProxyEngineFactory::class.java.getResourceAsStream(resource) },
        createWorkspace = ::createPrivateDirectory,
        setPermissions = ::setPrivatePermissions,
        deleteTree = ::deleteTree,
        createAdapter = ::createAdapter,
        registerMasque = { binary, registrationDirectory, acceptedTerms ->
            val adapter = DesktopMasqueAdapter(binary, registrationDirectory)
            try {
                adapter.register(acceptedTerms)
            } catch (failure: Throwable) {
                if (adapter.hasPendingRegistrationCleanup) {
                    throw DesktopStagedCleanupPending(failure, adapter::close)
                }
                throw failure
            }
        },
        listOperaServers = { binary, catalogDirectory, region ->
            val catalog = OperaDesktopServerCatalog(binary.toFile(), catalogDirectory.toFile())
            try {
                catalog.listBlocking(region)
            } catch (failure: Throwable) {
                if (catalog.hasPendingCleanup) {
                    throw DesktopStagedCleanupPending(failure, catalog::close)
                }
                throw failure
            }
        },
    )

    internal fun createAdapter(engineId: String, binary: Path, workspace: Path): DesktopLoopbackOnlyProxyEngine =
        when (engineId) {
            MASQUE_ID -> DesktopMasqueAdapter(binary, workspace)
            OPERA_ID -> OperaDesktopEngine(binary, workspace)
            else -> error("Unsupported desktop proxy engine")
        }

    fun supportedEngineIds(): Set<String> = implementation.supportedEngineIds()

    suspend fun listOperaServers(region: OperaDesktopRegion): List<OperaDesktopServer> =
        implementation.listOperaServers(region)

    fun registerMasque(acceptedTerms: Boolean): MasqueProfile = implementation.registerMasque(acceptedTerms)

    internal fun stopMasqueRegistrationAndClose(): Boolean = implementation.stopMasqueRegistrationAndClose()

    internal fun stopOperaCatalogAndClose(): Boolean = implementation.stopOperaCatalogAndClose()

    fun create(engineId: String): DesktopProxyEngine = implementation.create(engineId)

    private val PRIVATE_DIRECTORY_PERMISSIONS = EnumSet.of(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE,
    )

    private fun createPrivateDirectory(): Path {
        val permissions = PosixFilePermissions.asFileAttribute(PRIVATE_DIRECTORY_PERMISSIONS)
        return try {
            Files.createTempDirectory("ozero-desktop-proxy-", permissions)
        } catch (_: UnsupportedOperationException) {
            Files.createTempDirectory("ozero-desktop-proxy-")
        }
    }

    private fun setPrivatePermissions(path: Path, permissions: Set<PosixFilePermission>) {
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
}

/** Per-instance factory so runtime staging and adapter lifecycle can be tested without native binaries. */
internal class DesktopProxyEngineFactoryImplementation(
    private val resourceOpener: (String) -> InputStream?,
    private val createWorkspace: () -> Path,
    private val setPermissions: (Path, Set<PosixFilePermission>) -> Unit,
    private val deleteTree: (Path) -> Unit,
    private val createAdapter: (String, Path, Path) -> DesktopLoopbackOnlyProxyEngine,
    private val registerMasque: (Path, Path, Boolean) -> MasqueProfile,
    private val listOperaServers: (Path, Path, OperaDesktopRegion) -> List<OperaDesktopServer>,
    private val maxRuntimeBytes: Long = MAX_RUNTIME_BYTES,
) {
    private val registrationOwner = DesktopStagedProcessOwner("MASQUE registration", deleteTree)
    private val catalogOwner = DesktopStagedProcessOwner("Opera server check", deleteTree)
    private val catalogRequests = Mutex()

    fun supportedEngineIds(): Set<String> = setOf(
        DesktopProxyEngineFactory.MASQUE_ID,
        DesktopProxyEngineFactory.OPERA_ID,
    )

    suspend fun listOperaServers(region: OperaDesktopRegion): List<OperaDesktopServer> = catalogRequests.withLock {
        // Region changes cancel the previous listing. Do not stage the next
        // native runtime until its actual retirement (not just UI cancellation).
        runInterruptible(Dispatchers.IO) {
            val target = target(DesktopProxyEngineFactory.OPERA_ID)
            catalogOwner.run(createWorkspace) { workspace ->
                val binary = workspace.resolve(target.fileName)
                copyResource(target.resource, binary)
                setPermissions(binary, PRIVATE_EXECUTABLE_PERMISSIONS)
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                listOperaServers(binary, workspace.resolve("catalog"), region)
            }
        }
    }

    fun stopOperaCatalogAndClose(): Boolean = catalogOwner.stopAndClose()

    fun registerMasque(acceptedTerms: Boolean): MasqueProfile {
        require(acceptedTerms) { "Cloudflare terms must be accepted explicitly" }
        val target = target(DesktopProxyEngineFactory.MASQUE_ID)
        return registrationOwner.run(createWorkspace) { workspace ->
            val binary = workspace.resolve(target.fileName)
            copyResource(target.resource, binary)
            setPermissions(binary, PRIVATE_EXECUTABLE_PERMISSIONS)
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            registerMasque(binary, workspace.resolve("masque-registration"), acceptedTerms)
        }
    }

    fun stopMasqueRegistrationAndClose(): Boolean = registrationOwner.stopAndClose()

    fun create(engineId: String): DesktopProxyEngine {
        require(engineId in supportedEngineIds()) { "Unsupported desktop proxy engine" }
        val target = target(engineId)
        val workspace = createWorkspace()
        try {
            val binary = workspace.resolve(target.fileName)
            copyResource(target.resource, binary)
            setPermissions(binary, PRIVATE_EXECUTABLE_PERMISSIONS)
            target.readyHook?.let { hook ->
                val hookPath = workspace.resolve(hook.fileName)
                copyResource(hook.resource, hookPath)
                setPermissions(hookPath, PRIVATE_EXECUTABLE_PERMISSIONS)
            }
            val delegate = createAdapter(engineId, binary, workspace.resolve(engineDataDirectory(engineId)))
            return ManagedDesktopProxyEngine(delegate, workspace, deleteTree)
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
            DesktopProxyEngineFactory.MASQUE_ID -> if (platform.startsWith("windows")) "usque.exe" else "usque"
            DesktopProxyEngineFactory.OPERA_ID ->
                if (platform.startsWith("windows")) "opera-proxy.exe" else "opera-proxy"
            else -> error("Unsupported desktop proxy engine")
        }
        val readyHook = if (engineId == DesktopProxyEngineFactory.MASQUE_ID) {
            val hookFileName =
                if (platform.startsWith("windows")) "ozero-masque-ready.exe" else "ozero-masque-ready"
            RuntimeTargetHook("/native/masque/$platform/$hookFileName", hookFileName)
        } else {
            null
        }
        return RuntimeTarget("/native/${engineFolder(engineId)}/$platform/$fileName", fileName, readyHook)
    }

    private fun engineFolder(engineId: String): String = when (engineId) {
        DesktopProxyEngineFactory.MASQUE_ID -> "masque"
        DesktopProxyEngineFactory.OPERA_ID -> "opera"
        else -> error("Unsupported desktop proxy engine")
    }

    private fun engineDataDirectory(engineId: String): String = when (engineId) {
        DesktopProxyEngineFactory.MASQUE_ID -> "masque-data"
        DesktopProxyEngineFactory.OPERA_ID -> "opera-data"
        else -> error("Unsupported desktop proxy engine")
    }

    private fun copyResource(resource: String, destination: Path) {
        val source = resourceOpener(resource)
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
            if (total > maxRuntimeBytes) throw IOException("A desktop proxy runtime exceeds the size limit.")
            output.write(buffer, 0, count)
        }
        if (total == 0L) throw IOException("A required desktop proxy runtime is empty.")
    }

    private data class RuntimeTarget(
        val resource: String,
        val fileName: String,
        val readyHook: RuntimeTargetHook? = null,
    )

    private data class RuntimeTargetHook(val resource: String, val fileName: String)

    internal companion object {
        const val MAX_RUNTIME_BYTES = 256L * 1024 * 1024
        val PRIVATE_EXECUTABLE_PERMISSIONS = EnumSet.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE,
        )
    }
}

private class ManagedDesktopProxyEngine(
    private val delegate: DesktopLoopbackOnlyProxyEngine,
    private val workspace: Path,
    private val deleteTree: (Path) -> Unit,
) : DesktopLoopbackOnlyProxyEngine, AutoCloseable {
    private var delegateClosed = false
    private var closed = false
    override val id: String get() = delegate.id

    @Synchronized
    override fun start(configJson: String): ProxyEngineSession {
        check(!delegateClosed && !closed) { "Desktop proxy runtime is closed" }
        return delegate.start(configJson)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        if (!delegateClosed) {
            // Keep exact executable/session files until the actual child owner
            // confirms retirement. Retrying Stop must preserve those resources.
            (delegate as? AutoCloseable)?.close()
            delegateClosed = true
        }
        deleteTree(workspace)
        closed = true
    }
}

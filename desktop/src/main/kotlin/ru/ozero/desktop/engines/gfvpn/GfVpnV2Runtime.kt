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
    private val platformSupported = osName.lowercase(Locale.ROOT).startsWith("linux") &&
        architecture.lowercase(Locale.ROOT) in X64_ARCHITECTURES

    private val availableKinds: Set<GfVpnRuntimeKind> by lazy {
        if (!platformSupported) emptySet() else GfVpnRuntimeKind.entries.filterTo(mutableSetOf(), ::readRuntimePresence)
    }

    /** At least one usable packaged transport, not only a matching OS and architecture. */
    val supported: Boolean get() = availableKinds.isNotEmpty()

    internal fun unavailableReason(): String = if (platformSupported) MISSING_RUNTIME_MESSAGE else UNSUPPORTED_MESSAGE

    /** Checks packaged resources without extracting files or starting processes. */
    internal fun hasRuntime(kind: GfVpnRuntimeKind): Boolean = kind in availableKinds

    private fun readRuntimePresence(kind: GfVpnRuntimeKind): Boolean {
        val resource = RESOURCES.getValue(kind).first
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
        trafficProbe: (Int, SocksCredentials) -> Boolean = GfVpnTrafficProbe::verify,
    ): StagedGfVpnV2Engine {
        if (!platformSupported) throw UnsupportedOperationException(UNSUPPORTED_MESSAGE)
        check(supported) { MISSING_RUNTIME_MESSAGE }
        val workspace = createWorkspace()
        val staged = mutableMapOf<GfVpnRuntimeKind, Path?>()
        val binaries: (GfVpnRuntimeKind) -> Path? = { kind ->
            synchronized(staged) { staged.getOrPut(kind) { stage(kind, workspace) } }
        }
        val engine = GfVpnV2Engine(
            binaries, workspace.resolve("sessions"), ipv4Hosts = ipv4Hosts, ipv6Enabled = ipv6Enabled,
            processStarter = processStarter,
            trafficProbe = trafficProbe,
        )
        return StagedGfVpnV2Engine(engine, workspace)
    }

    private fun stage(kind: GfVpnRuntimeKind, workspace: Path): Path? {
        val (resource, name) = RESOURCES.getValue(kind)
        val input = resourceOpener(resource) ?: return null
        val target = workspace.resolve(name)
        input.use { source -> Files.newOutputStream(target).use { output -> copyBounded(source, output) } }
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rwx------"))
        return target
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
        const val UNSUPPORTED_MESSAGE: String = "gfVPN v2 на ПК пока доступен только в Linux x64 (.deb)"
        const val MISSING_RUNTIME_MESSAGE: String = "Runtime gfVPN отсутствует в пакете или недоступен."
        private val X64_ARCHITECTURES = setOf("amd64", "x86_64", "x64")
        private val RESOURCES = mapOf(
            GfVpnRuntimeKind.XRAY to ("/native/gfvpn/linux-x86_64/xray" to "xray"),
            GfVpnRuntimeKind.HYSTERIA to ("/native/gfvpn/linux-x86_64/hysteria" to "hysteria"),
            GfVpnRuntimeKind.SINGBOX to ("/native/singbox/linux-x86_64/sing-box" to "sing-box"),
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

        internal fun createWorkspace(root: Path): Path =
            DesktopExecutableWorkspace.createInCache(root, "ozero-gfvpn-")

        /** Launches a runtime so it receives SIGTERM if the desktop JVM dies. */
        fun startParentBound(builder: ProcessBuilder): Process =
            startParentBoundProcess(builder.command(parentBoundCommand(builder.command())))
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
        if (!Files.exists(workspace)) return
        Files.walk(workspace).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }
}

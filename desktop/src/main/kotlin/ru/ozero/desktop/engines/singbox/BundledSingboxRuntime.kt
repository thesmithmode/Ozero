package ru.ozero.desktop.engines.singbox

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.Collections
import java.util.EnumSet
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import ru.ozero.desktop.engines.gfvpn.isPublicSourceAddress
import ru.ozero.desktop.settings.DESKTOP_SUBSCRIPTION_SOCKS_PORT
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.settings.DesktopExecutableWorkspace
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopProxyRuntimeController
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.linux.LinuxHevPrivilegedProvider
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.linux.linuxHelperInstallHint
import ru.ozero.desktop.vpn.routing.DesktopRoutePlanFactory
import ru.ozero.desktop.vpn.windows.WindowsHevPrivilegedProvider
import ru.ozero.singboxconfig.EnterpriseVpnConfig
import ru.ozero.singboxfmt.LocalProxyBean
import ru.ozero.singboxsubscription.parser.EnterpriseVpnParser

class BundledSingboxRuntime internal constructor(
    internal val executable: Path,
    internal val runtimeDirectory: Path,
) : AutoCloseable {
    fun createEngine(profile: SingboxDesktopProfile): SingboxDesktopProxyEngine {
        require(!profile.manualOnly) { "A manual profile requires its own runtime." }
        require(profile.socksHost == LOOPBACK_SOCKS_HOST) {
            "The sing-box profile must listen on 127.0.0.1."
        }
        return SingboxDesktopProxyEngine(
            executable = executable,
            privateDataDirectory = runtimeDirectory,
            socksPort = profile.socksPort,
            socksHost = profile.socksHost,
        )
    }

    override fun close() {
        deleteTree(runtimeDirectory)
    }

    companion object {
        private const val LOOPBACK_SOCKS_HOST = "127.0.0.1"
        private const val MAX_EXECUTABLE_BYTES = 256L * 1024 * 1024
        private const val MAX_LIBRARY_BYTES = 256L * 1024 * 1024

        fun extract(): BundledSingboxRuntime = extractRuntime(endpoint = false)

        internal fun extractEnterpriseVpn(): BundledSingboxRuntime = extractRuntime(endpoint = true)

        private fun extractRuntime(endpoint: Boolean): BundledSingboxRuntime {
            val target = runtimeTarget()
            val directory = createPrivateDirectory()
            try {
                val executable = directory.resolve(target.executableName)
                val resource = if (endpoint) {
                    target.executableResource.replace("/native/singbox/", "/native/endpoint/")
                } else {
                    val library = directory.resolve(target.libraryName)
                    copyResource(target.libraryResource, library, MAX_LIBRARY_BYTES)
                    setPermissions(library, PRIVATE_FILE_PERMISSIONS)
                    target.executableResource
                }
                copyResource(resource, executable, MAX_EXECUTABLE_BYTES)
                setPermissions(executable, EXECUTABLE_PERMISSIONS)
                return BundledSingboxRuntime(executable, directory)
            } catch (failure: Throwable) {
                runCatching { deleteTree(directory) }.onFailure(failure::addSuppressed)
                throw failure
            }
        }

        private fun runtimeTarget(): RuntimeTarget {
            val os = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
            val architecture = System.getProperty("os.arch").orEmpty().lowercase(Locale.ROOT)
            require(architecture in setOf("amd64", "x86_64", "x64")) {
                "The bundled sing-box runtime is available on x64 only."
            }
            return when {
                os.startsWith("linux") -> RuntimeTarget(
                    executableResource = "/native/singbox/linux-x86_64/sing-box",
                    libraryResource = "/native/singbox/linux-x86_64/libcronet.so",
                    executableName = "sing-box",
                    libraryName = "libcronet.so",
                )
                os.startsWith("windows") -> RuntimeTarget(
                    executableResource = "/native/singbox/windows-x86_64/sing-box.exe",
                    libraryResource = "/native/singbox/windows-x86_64/libcronet.dll",
                    executableName = "sing-box.exe",
                    libraryName = "libcronet.dll",
                )
                else -> throw UnsupportedOperationException(
                    "The bundled sing-box runtime is available on Windows and Linux x64 only.",
                )
            }
        }

        private fun createPrivateDirectory(): Path = DesktopExecutableWorkspace.create("ozero-singbox-")

        private fun copyResource(resource: String, target: Path, maxBytes: Long) {
            val input = BundledSingboxRuntime::class.java.getResourceAsStream(resource)
                ?: throw IOException("A bundled sing-box runtime file is missing.")
            input.use { source ->
                Files.createFile(target)
                setPermissions(target, PRIVATE_FILE_PERMISSIONS)
                Files.newOutputStream(target).use { destination ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        val count = source.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > maxBytes) throw IOException("A bundled sing-box runtime file is too large.")
                        destination.write(buffer, 0, count)
                    }
                    if (total == 0L) throw IOException("A bundled sing-box runtime file is empty.")
                }
            }
        }

        private fun setPermissions(path: Path, permissions: Set<PosixFilePermission>) {
            try {
                Files.setPosixFilePermissions(path, permissions)
            } catch (_: UnsupportedOperationException) {
            }
        }

        private fun deleteTree(root: Path) {
            if (!Files.exists(root)) return
            Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }

        private data class RuntimeTarget(
            val executableResource: String,
            val libraryResource: String,
            val executableName: String,
            val libraryName: String,
        )

        private val PRIVATE_FILE_PERMISSIONS = EnumSet.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
        )
        private val EXECUTABLE_PERMISSIONS = EnumSet.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE,
        )
    }
}

class SingboxDesktopProfile private constructor(
    val socksHost: String,
    val socksPort: Int,
    val upstreamHosts: List<String>,
    internal val sourceJson: String,
    internal val isEnterpriseVpn: Boolean = false,
    internal val isLocalProxy: Boolean = false,
) {
    internal val manualOnly: Boolean get() = isEnterpriseVpn || isLocalProxy

    override fun toString(): String = "SingboxDesktopProfile(redacted)"

    companion object {
        private const val MAX_PROFILE_BYTES = 2 * 1024 * 1024

        fun read(path: Path): SingboxDesktopProfile {
            if (!Files.isRegularFile(path)) throw IOException("Not a regular sing-box profile file.")
            val bytes = Files.newInputStream(path).use { input ->
                val data = input.readNBytes(MAX_PROFILE_BYTES + 1)
                require(data.size <= MAX_PROFILE_BYTES) { "The sing-box JSON profile is too large." }
                data
            }
            require(bytes.isNotEmpty()) { "The sing-box JSON profile is empty." }
            val json = try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
            } catch (failure: CharacterCodingException) {
                throw IllegalArgumentException("The sing-box JSON profile must use UTF-8.", failure)
            }
            return parse(json)
        }

        fun parse(json: String): SingboxDesktopProfile {
            require(json.isNotBlank()) { "The sing-box JSON profile is empty." }
            require(json.toByteArray(Charsets.UTF_8).size <= MAX_PROFILE_BYTES) {
                "The sing-box JSON profile is too large."
            }
            EnterpriseVpnParser.parse(json)?.let { bean ->
                require(':' !in bean.serverAddress && isPublicSourceAddress(bean.serverAddress)) {
                    "Для подключения требуется публичный IPv4-адрес VPN-сервера."
                }
                return SingboxDesktopProfile(
                    socksHost = "127.0.0.1",
                    socksPort = DESKTOP_SUBSCRIPTION_SOCKS_PORT,
                    upstreamHosts = listOf(bean.serverAddress),
                    sourceJson = EnterpriseVpnConfig.profile(bean),
                    isEnterpriseVpn = true,
                )
            }
            LocalProxyBean.fromJson(json)?.let { bean ->
                return SingboxDesktopProfile(
                    socksHost = "127.0.0.1",
                    socksPort = DESKTOP_SUBSCRIPTION_SOCKS_PORT,
                    upstreamHosts = emptyList(),
                    sourceJson = bean.toJson(),
                    isLocalProxy = true,
                )
            }
            val inspected = SingboxDesktopConfigInspector.inspect(json)
            require(inspected.socksHost == "127.0.0.1") {
                "The sing-box profile must listen on 127.0.0.1."
            }
            return SingboxDesktopProfile(
                socksHost = inspected.socksHost,
                socksPort = inspected.socksPort,
                upstreamHosts = inspected.upstreamHosts,
                sourceJson = json,
            )
        }
    }
}

class SingboxDesktopConnection internal constructor(
    private val controller: DesktopProxyRuntimeController,
    private val engineFactory: ((SingboxDesktopProfile) -> DesktopProxyEngine)? = null,
) : AutoCloseable {
    constructor() : this(DesktopVpnControllerAdapter(DesktopVpnController()))
    internal constructor(engineFactory: (SingboxDesktopProfile) -> DesktopProxyEngine) :
        this(DesktopVpnControllerAdapter(DesktopVpnController()), engineFactory)

    private enum class Operation {
        CONNECT,
        DISCONNECT,
    }

    data class Snapshot(
        val state: DesktopVpnController.State,
        val operationPending: Boolean,
        val disconnecting: Boolean,
        val errorMessage: String?,
        val diagnosticFailure: Throwable? = null,
    )

    data class VersionedSnapshot(val version: Long, val snapshot: Snapshot)

    private val lock = Any()
    private val _observedState = MutableStateFlow(VersionedSnapshot(0, snapshot()))
    val observedState: StateFlow<VersionedSnapshot> = _observedState.asStateFlow()

    private fun publishSnapshot() = synchronized(lock) {
        val previous = _observedState.value
        _observedState.value = VersionedSnapshot(previous.version + 1, snapshot())
    }
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ozero-desktop-vpn").apply { isDaemon = true }
    }

    @Volatile
    private var operation: Operation? = null

    @Volatile
    private var errorMessage: String? = null

    @Volatile
    private var diagnosticFailure: Throwable? = null

    @Volatile
    private var cancelConnectRequested = false

    @Volatile
    private var runtime: BundledSingboxRuntime? = null

    @Volatile
    private var engine: DesktopProxyEngine? = null

    private var closed = false
    private var closeTask: Future<Boolean>? = null

    fun refreshSnapshot(): Snapshot = synchronized(lock) {
        val next = snapshot()
        val previous = _observedState.value
        if (previous.snapshot != next) {
            _observedState.value = VersionedSnapshot(previous.version + 1, next)
        }
        next
    }

    fun snapshot(): Snapshot = synchronized(lock) {
        val currentOperation = operation
        val controllerState = controller.currentState
        val cleanupPending = controllerState == DesktopVpnController.State.STOPPED &&
            currentOperation == null &&
            (engine != null || runtime != null)
        val currentState = when {
            cleanupPending -> DesktopVpnController.State.FAILED
            controllerState == DesktopVpnController.State.STOPPED && currentOperation == Operation.DISCONNECT ->
                DesktopVpnController.State.STOPPING
            else -> controllerState
        }
        val fallbackError = if (currentState == DesktopVpnController.State.FAILED) {
            "Туннель завершился с ошибкой или очистка не завершена. Нажмите «Отключить», чтобы повторить."
        } else {
            null
        }
        Snapshot(
            state = currentState,
            operationPending = currentOperation != null,
            disconnecting = currentOperation == Operation.DISCONNECT,
            errorMessage = errorMessage ?: fallbackError,
            diagnosticFailure = diagnosticFailure ?: controller.currentFailure,
        )
    }

    fun markVerified(): Boolean = synchronized(lock) {
        controller.markVerified().also { if (it) publishSnapshot() }
    }

    fun connect(
        profile: SingboxDesktopProfile,
        wrapperProfiles: List<SingboxDesktopProfile> = emptyList(),
        bypassLan: Boolean = false,
    ) = scheduleConnect(profile, wrapperProfiles, bypassLan, null)

    internal fun connectWithOutcome(
        profile: SingboxDesktopProfile,
        wrapperProfiles: List<SingboxDesktopProfile> = emptyList(),
        bypassLan: Boolean = false,
    ): CompletableFuture<DesktopEngineStartOutcome> {
        val outcome = CompletableFuture<DesktopEngineStartOutcome>()
        scheduleConnect(profile, wrapperProfiles, bypassLan, outcome)
        return outcome
    }

    private fun scheduleConnect(
        profile: SingboxDesktopProfile,
        wrapperProfiles: List<SingboxDesktopProfile>,
        bypassLan: Boolean,
        outcome: CompletableFuture<DesktopEngineStartOutcome>?,
    ) {
        synchronized(lock) {
            if (closed ||
                operation != null ||
                controller.currentState != DesktopVpnController.State.STOPPED ||
                engine != null ||
                runtime != null
            ) {
                outcome?.complete(DesktopEngineStartOutcome.Rejected)
                return
            }
            operation = Operation.CONNECT
            errorMessage = null
            diagnosticFailure = null
            cancelConnectRequested = false
            publishSnapshot()
            executor.execute {
                var startOutcome: DesktopEngineStartOutcome = DesktopEngineStartOutcome.Failed(
                    cleanupComplete = false,
                    message = "The sing-box startup result is unknown; cleanup could not be confirmed.",
                )
                try {
                    val connectionProfile = if (wrapperProfiles.isEmpty()) {
                        profile
                    } else {
                        val chainedJson = DesktopSingboxChainConfig.build(
                            profile.sourceJson,
                            wrapperProfiles.map(SingboxDesktopProfile::sourceJson),
                        )
                        SingboxDesktopProfile.parse(chainedJson)
                    }
                    val tunnelConfig = HevSocksTunnelConfig()
                    val routePlan = DesktopRoutePlanFactory.create(
                        tunnelConfig = tunnelConfig,
                        upstreamHosts = connectionProfile.upstreamHosts,
                        bypassLan = bypassLan,
                    )
                    val activeEngine = (
                        engineFactory?.invoke(connectionProfile) ?: run {
                            val bundle = runtime ?: BundledSingboxRuntime.extract().also { runtime = it }
                            bundle.createEngine(connectionProfile)
                        }
                        ).also { engine = it }
                    val state = controller.connect(
                        engine = activeEngine,
                        configJson = connectionProfile.sourceJson,
                        tunnelConfig = tunnelConfig,
                        routePlan = routePlan,
                        privilegedProvider = currentPrivilegedProvider(),
                    )
                    check(
                        state == DesktopVpnController.State.ACTIVE_UNVERIFIED &&
                            controller.currentState == DesktopVpnController.State.ACTIVE_UNVERIFIED
                    ) { "Sing-box did not reach an active startup state" }
                    if (cancelConnectRequested) {
                        val stopped = controller.stop() == DesktopVpnController.State.STOPPED && closeRuntimeIfIdle()
                        if (stopped) {
                            errorMessage = null
                            diagnosticFailure = null
                            startOutcome = DesktopEngineStartOutcome.Cancelled
                        } else {
                            diagnosticFailure = diagnosticFailure
                                ?: IllegalStateException("Sing-box cancellation cleanup is incomplete")
                            val message = "Не удалось завершить очистку после отмены. Нажмите «Отключить» повторно."
                            errorMessage = message
                            startOutcome = DesktopEngineStartOutcome.Failed(false, message)
                        }
                    } else {
                        startOutcome = DesktopEngineStartOutcome.Started
                    }
                } catch (failure: Throwable) {
                    diagnosticFailure = failure
                    val helperFailure = structuredLinuxHelperFailure(failure)
                    val failureMessage = safeConnectError(failure, helperFailure)
                    val stopState = if (controller.currentState == DesktopVpnController.State.STOPPED) {
                        DesktopVpnController.State.STOPPED
                    } else {
                        try {
                            controller.stop()
                        } catch (stopFailure: Throwable) {
                            diagnosticFailure = stopFailure
                            DesktopVpnController.State.FAILED
                        }
                    }
                    val cleaned = stopState == DesktopVpnController.State.STOPPED && closeRuntimeIfIdle()
                    diagnosticFailure?.let { addSuppressedFailure(failure, it) }
                    if (cancelConnectRequested && cleaned) {
                        errorMessage = null
                        diagnosticFailure = null
                        startOutcome = DesktopEngineStartOutcome.Cancelled
                    } else {
                        diagnosticFailure = failure
                        val message = if (cleaned) {
                            failureMessage
                        } else {
                            "$failureMessage Не удалось завершить очистку; нажмите «Отключить» повторно."
                        }
                        errorMessage = message
                        startOutcome = DesktopEngineStartOutcome.Failed(
                            cleanupComplete = cleaned,
                            message = message,
                            errorCode = helperFailure?.errorCode,
                            conflictInterface = helperFailure?.conflictInterface,
                            conflictOwner = helperFailure?.conflictOwner,
                            handoverManager = helperFailure?.handoverManager,
                        )
                    }
                } finally {
                    synchronized(lock) {
                        operation = null
                        cancelConnectRequested = false
                        publishSnapshot()
                    }
                    outcome?.complete(startOutcome)
                }
            }
        }
    }

    fun cancelConnect(): Boolean = synchronized(lock) {
        if (operation != Operation.CONNECT) return@synchronized false
        cancelConnectRequested = true
        true
    }

    fun disconnect() {
        synchronized(lock) {
            if (closed || operation != null || !hasPendingCleanup()) return
            operation = Operation.DISCONNECT
            errorMessage = null
            diagnosticFailure = null
            publishSnapshot()
            executor.execute {
                try {
                    val state = controller.stop()
                    if (state == DesktopVpnController.State.STOPPED) {
                        if (!closeRuntimeIfIdle()) {
                            errorMessage =
                                "Не удалось полностью остановить sing-box или удалить его временные файлы. Повторите отключение."
                        }
                    } else {
                        errorMessage =
                            "Не удалось очистить системный туннель. Нажмите «Отключить», чтобы повторить попытку."
                    }
                } catch (failure: Throwable) {
                    diagnosticFailure = failure
                    errorMessage =
                        "Не удалось отключить системный туннель. Нажмите «Отключить», чтобы повторить попытку."
                } finally {
                    synchronized(lock) {
                        operation = null
                        publishSnapshot()
                    }
                }
            }
        }
    }

    fun stopAndClose(): Boolean {
        val stopTask = synchronized(lock) {
            closeTask?.let { return@synchronized it }
            if (closed) return true
            closed = true
            if (operation == Operation.CONNECT) cancelConnectRequested = true
            executor.submit<Boolean> {
                synchronized(lock) {
                    operation = Operation.DISCONNECT
                    errorMessage = null
                    diagnosticFailure = null
                    publishSnapshot()
                }
                try {
                    val state = controller.stop()
                    if (state != DesktopVpnController.State.STOPPED) {
                        errorMessage =
                            "Не удалось очистить системный туннель. Нажмите «Отключить», чтобы повторить попытку."
                        return@submit false
                    }
                    closeRuntimeIfIdle().also { if (it) executor.shutdown() }
                } catch (failure: Throwable) {
                    diagnosticFailure = failure
                    errorMessage =
                        "Не удалось отключить системный туннель. Нажмите «Отключить», чтобы повторить попытку."
                    false
                } finally {
                    synchronized(lock) {
                        operation = null
                        publishSnapshot()
                    }
                }
            }.also { closeTask = it }
        }
        var completed = false
        val stopped = try {
            stopTask.get(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS).also { completed = true }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("sing-box", "Stop sing-box runtime", failure)
            false
        }
        if (stopped) {
            executor.shutdown()
        } else if (completed) {
            synchronized(lock) {
                if (closeTask === stopTask) {
                    closeTask = null
                    closed = false
                }
            }
        }
        return stopped
    }

    override fun close() {
        stopAndClose()
    }

    private fun closeRuntimeIfIdle(): Boolean {
        if (controller.currentState != DesktopVpnController.State.STOPPED) return false
        try {
            (engine as? AutoCloseable)?.close()
            engine = null
            runtime?.close()
            runtime = null
            diagnosticFailure = null
            return true
        } catch (failure: Exception) {
            errorMessage = "Не удалось полностью остановить sing-box или удалить его временные файлы."
            diagnosticFailure = failure
            return false
        }
    }

    private fun hasPendingCleanup(): Boolean = controller.currentState != DesktopVpnController.State.STOPPED ||
        engine != null ||
        runtime != null

    companion object {
        private const val STOP_TIMEOUT_SECONDS = 20L
    }

    private fun currentPrivilegedProvider(): HevPrivilegedProvider = when {
        System.getProperty("os.name").startsWith("Linux", ignoreCase = true) ->
            LinuxHevPrivilegedProvider()
        System.getProperty("os.name").startsWith("Windows", ignoreCase = true) ->
            WindowsHevPrivilegedProvider()
        else -> throw UnsupportedOperationException("The desktop tunnel supports Windows and Linux only.")
    }

    private fun safeConnectError(
        failure: Throwable,
        helperFailure: LinuxHelperBrokerException?,
    ): String {
        helperFailure?.missingDependency?.installHint?.takeIf(String::isNotBlank)?.let { return it }
        helperFailure?.message?.takeIf(String::isNotBlank)?.let { return DesktopLogStore.sanitizeNetworkOutput(it) }
        linuxHelperInstallHint(failure)?.let { return it }
        return when (failure) {
            is UnsupportedOperationException ->
                failure.message?.let(DesktopLogStore::sanitizeNetworkOutput)
                    ?: "Подключение на этой платформе недоступно."
            is IllegalArgumentException ->
                failure.message?.let(DesktopLogStore::sanitizeNetworkOutput) ?: "Профиль sing-box не поддерживается."
            else -> when {
                System.getProperty("os.name").startsWith("Windows", ignoreCase = true) ->
                    "Подключение не удалось. Проверьте установленную системную VPN-службу Windows и профиль."
                System.getProperty("os.name").startsWith("Linux", ignoreCase = true) ->
                    "Подключение не удалось. Проверьте права доступа к TUN и профиль sing-box."
                else -> "Подключение на этой платформе недоступно."
            }
        }
    }

    private fun structuredLinuxHelperFailure(failure: Throwable?): LinuxHelperBrokerException? {
        val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current = failure
        while (current != null && visited.add(current)) {
            val helperFailure = current as? LinuxHelperBrokerException
            if (helperFailure?.errorCode != null) return helperFailure
            current = current.cause
        }
        return null
    }

    private class DesktopVpnControllerAdapter(
        private val controller: DesktopVpnController,
    ) : DesktopProxyRuntimeController {
        override val currentState: DesktopVpnController.State get() = controller.state
        override val currentFailure: Throwable? get() = controller.failure

        override fun markVerified(): Boolean = controller.markVerified()

        override fun connect(
            engine: DesktopProxyEngine,
            configJson: String,
            tunnelConfig: HevSocksTunnelConfig,
            routePlan: ru.ozero.desktop.vpn.routing.RoutePlan,
            privilegedProvider: HevPrivilegedProvider,
        ): DesktopVpnController.State = controller.connect(
            engine,
            configJson,
            tunnelConfig,
            routePlan,
            privilegedProvider,
        )

        override fun stop(): DesktopVpnController.State = controller.stop()
    }
}

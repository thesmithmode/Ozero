package ru.ozero.desktop.engines.singbox

import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import ru.ozero.desktop.settings.parentBoundCommand
import ru.ozero.desktop.settings.startParentBoundProcess

/**
 * Process-level adapter for a separately installed or bundled sing-box CLI.
 *
 * ProcessRunning means only that the CLI process is alive. It is not proof of a working
 * tunnel; the desktop tunnel adapter and traffic verification must be integrated before
 * the UI can report a connected VPN.
 */
class DesktopSingboxProcess(
    executable: Path,
    private val startupTimeoutSeconds: Long = 8,
    private val shutdownTimeoutSeconds: Long = 3,
    private val processStarter: (ProcessBuilder) -> Process = ::startParentBoundProcess,
) : AutoCloseable {
    private val executable: Path = executable.toAbsolutePath().normalize()
    private val lock = Any()

    @Volatile private var activeProcess: Process? = null

    @Volatile private var activeConfig: Path? = null

    @Volatile private var currentState: State = State.Stopped
    private var activeExitSignal: CompletableFuture<Int>? = null
    private var generation = 0L
    private var startupOperation: StartupOperation? = null
    private var startInFlight = false
    private var stopping = false
    private var stopCleanupComplete = false
    private val pendingProcessCleanup = LinkedHashMap<Process, Path?>()

    fun state(): State = synchronized(lock) {
        if (stopping && !stopCleanupComplete) State.Failed("sing-box shutdown is in progress.") else currentState
    }

    fun exitSignal(): CompletionStage<Int>? = synchronized(lock) {
        activeExitSignal?.minimalCompletionStage()
    }

    // The child can exit before the asynchronous onExit callback updates currentState.
    internal fun runningExitSignal(): CompletionStage<Int>? = synchronized(lock) {
        if (activeProcess?.isAlive == true) activeExitSignal?.minimalCompletionStage() else null
    }

    fun availability(): Availability {
        val os = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
        if (!os.contains("linux") && !os.contains("windows")) {
            return Availability(false, false, "Only Linux and Windows are targeted.")
        }
        if (!Files.isRegularFile(executable)) {
            return Availability(true, false, "sing-box executable is not installed or bundled.")
        }
        if (os.contains("linux") && !Files.isExecutable(executable)) {
            return Availability(true, false, "sing-box executable is not executable.")
        }
        return Availability(true, true, null)
    }

    /**
     * Validates and starts sing-box with JSON config. Call off the UI thread: validation
     * waits up to startupTimeoutSeconds. Keep privateDataDirectory inside app-private data.
     */
    fun start(
        configJson: String,
        privateDataDirectory: Path,
        readinessProbe: (() -> Boolean)? = null,
        readinessTimeoutMillis: Long = TimeUnit.SECONDS.toMillis(startupTimeoutSeconds),
    ): State = start(configJson, privateDataDirectory, readinessProbe, readinessTimeoutMillis) {}

    internal fun start(
        configJson: String,
        privateDataDirectory: Path,
        readinessProbe: (() -> Boolean)?,
        onStartupOutput: (String) -> Unit,
    ): State = start(
        configJson,
        privateDataDirectory,
        readinessProbe,
        TimeUnit.SECONDS.toMillis(startupTimeoutSeconds),
        onStartupOutput,
    )

    internal fun start(
        configJson: String,
        privateDataDirectory: Path,
        readinessProbe: (() -> Boolean)?,
        readinessTimeoutMillis: Long,
        onStartupOutput: (String) -> Unit,
    ): State = startupCoordinator.start(
        configJson,
        privateDataDirectory,
        readinessProbe,
        readinessTimeoutMillis,
        onStartupOutput,
    )

    /** The endpoint CLI accepts "-c stdin". Never persist the VPN credentials with the executable. */
    internal fun startFromStdin(
        configJson: String,
        privateDataDirectory: Path,
        readinessProbe: () -> Boolean,
        readinessTimeoutMillis: Long,
    ): State = startupCoordinator.start(
        configJson,
        privateDataDirectory,
        readinessProbe,
        readinessTimeoutMillis,
        onStartupOutput = {},
        useStdin = true,
    )

    private val startupCoordinator = StartupCoordinator()

    private inner class StartupCoordinator {
        private fun cancelledStartupSnapshot(): State = synchronized(lock) {
            if (stopping && !stopCleanupComplete) State.Stopped else currentState
        }

        fun start(
            configJson: String,
            privateDataDirectory: Path,
            readinessProbe: (() -> Boolean)?,
            readinessTimeoutMillis: Long,
            onStartupOutput: (String) -> Unit,
            useStdin: Boolean = false,
        ): State {
            val reservation = reserveStart() ?: return state()
            try {
                reservation.staleExitSignal?.cancel(false)
                reservation.staleConfigs.forEach(::deleteConfig)
                return startReserved(
                    reservation.operation,
                    configJson,
                    privateDataDirectory,
                    readinessProbe,
                    readinessTimeoutMillis,
                    onStartupOutput,
                    useStdin,
                )
            } finally {
                synchronized(lock) { startInFlight = false }
            }
        }

        private fun reserveStart(): StartReservation? = synchronized(lock) {
            val startupBusy = startInFlight || startupOperation != null
            if (stopping || startupBusy || isProcessAliveOrCleanupPending()) {
                return@synchronized null
            }
            generation += 1
            val staleConfigs = (listOfNotNull(activeConfig) + pendingProcessCleanup.values.filterNotNull()).distinct()
            pendingProcessCleanup.clear()
            activeConfig = null
            activeProcess = null
            val staleExitSignal = activeExitSignal
            activeExitSignal = null
            val operation = StartupOperation(generation).also {
                startupOperation = it
                startInFlight = true
                currentState = State.Stopped
            }
            StartReservation(operation, staleConfigs, staleExitSignal)
        }

        private fun isProcessAliveOrCleanupPending(): Boolean =
            activeProcess?.isAlive == true || pendingProcessCleanup.keys.any { it.isAlive }

        private fun startReserved(
            operation: StartupOperation,
            configJson: String,
            privateDataDirectory: Path,
            readinessProbe: (() -> Boolean)?,
            readinessTimeoutMillis: Long,
            onStartupOutput: (String) -> Unit,
            useStdin: Boolean,
        ): State {
            val availability = availability()
            if (!availability.canStart) return failStartup(operation, availability.reason ?: "sing-box is unavailable.")
            if (configJson.isBlank()) return failStartup(operation, "sing-box configuration is empty.")
            val config = if (useStdin) {
                LaunchConfig(privateDataDirectory, null, configJson)
            } else {
                val path = prepareConfig(operation, configJson, privateDataDirectory)
                    ?: return cancelledStartupSnapshot()
                LaunchConfig(privateDataDirectory, path, null)
            }
            if (!validateConfig(operation, config)) return cancelledStartupSnapshot()
            val process = launchProcess(operation, config) ?: return cancelledStartupSnapshot()
            return activateProcess(operation, process, config, readinessProbe, readinessTimeoutMillis, onStartupOutput)
        }

        private fun prepareConfig(operation: StartupOperation, configJson: String, privateDataDirectory: Path): Path? {
            val config = try {
                writePrivateConfig(configJson, privateDataDirectory)
            } catch (error: Exception) {
                failStartup(operation, "Could not create config (${error.javaClass.simpleName}).")
                return null
            }
            if (!attachConfig(operation, config)) {
                deleteConfig(config)
                return null
            }
            return config
        }

        private fun attachConfig(operation: StartupOperation, config: Path): Boolean = synchronized(lock) {
            if (!isCurrentLocked(operation)) return@synchronized false
            operation.config = config
            true
        }

        private fun validateConfig(operation: StartupOperation, input: LaunchConfig): Boolean {
            val config = input.file
            val check = try {
                runCheck(input, operation)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                failStartup(operation, "Sing-box validation failed (InterruptedException).", config)
                return false
            } catch (error: ValidationLaunchIOException) {
                failStartup(
                    operation,
                    "Could not launch config validation (${safeProcessFailure(error.original)}).",
                    config,
                )
                return false
            } catch (error: ValidationStageIOException) {
                failStartup(operation, "Could not validate config (${error.stage}; IOException).", config)
                return false
            } catch (error: Exception) {
                failStartup(operation, "Could not validate config (${safeProcessFailure(error)}).", config)
                return false
            }
            if (check == null || !isCurrent(operation)) {
                config?.let(::deleteConfigUnlessRetained)
                return false
            }
            if (check.timedOut || check.exitCode != 0) {
                val reason = if (check.timedOut) "validation timed out" else "config rejected (exit ${check.exitCode})"
                failStartup(operation, "sing-box $reason.", config)
                return false
            }
            return true
        }

        private fun launchProcess(operation: StartupOperation, input: LaunchConfig): Process? {
            val config = input.file
            val process = try {
                processStarter(
                    configuredProcessBuilder(
                        executable,
                        input.directory,
                        executable.toString(),
                        "run",
                        "-c",
                        input.argument,
                    ),
                )
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                failStartup(operation, "Sing-box startup failed (InterruptedException).", config)
                return null
            } catch (error: Exception) {
                failStartup(operation, "Could not start sing-box (${safeProcessFailure(error)}).", config)
                return null
            }
            if (!attachProcess(operation, process)) {
                if (terminateProcess(process, config)) config?.let(::deleteConfig)
                return null
            }
            return process
        }

        private fun activateProcess(
            operation: StartupOperation,
            process: Process,
            input: LaunchConfig,
            readinessProbe: (() -> Boolean)?,
            readinessTimeoutMillis: Long,
            onStartupOutput: (String) -> Unit,
        ): State {
            val config = input.file
            val pid: Long
            val observer: CompletableFuture<Int>
            try {
                val outputReader = captureOutput(process, onStartupOutput)
                input.deliver(process)
                if (!awaitReadiness(operation, process, readinessProbe, readinessTimeoutMillis)) {
                    val exitCode = runCatching { process.exitValue() }.getOrNull()
                    val reason = exitCode?.let { "sing-box exited during startup (exit $it)." }
                        ?: "sing-box did not become ready before startup timed out."
                    terminateProcess(process, config)
                    // Allow the bounded output reader to classify the child's final bind error.
                    // A descendant may retain the pipe, so never wait indefinitely.
                    outputReader.join(200)
                    return failStartup(operation, reason, config)
                }
                pid = process.pid()
                observer = process.onExit().thenApply(Process::exitValue)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                terminateProcess(process, config)
                return failStartup(operation, "Sing-box startup failed (InterruptedException).", config)
            } catch (error: Exception) {
                terminateProcess(process, config)
                return failStartup(operation, "Could not start sing-box (${safeProcessFailure(error)}).", config)
            }

            val exitSignal = CompletableFuture<Int>()
            val started = synchronized(lock) {
                if (!isCurrentLocked(operation)) {
                    false
                } else {
                    operation.process = null
                    operation.config = null
                    startupOperation = null
                    activeProcess = process
                    activeConfig = config
                    activeExitSignal = exitSignal
                    currentState = State.ProcessRunning(pid)
                    true
                }
            }
            if (!started) {
                if (terminateProcess(process, config)) config?.let(::deleteConfig)
                return cancelledStartupSnapshot()
            }
            watchExit(process, observer, exitSignal)
            return cancelledStartupSnapshot()
        }

        private fun awaitReadiness(
            operation: StartupOperation,
            process: Process,
            readinessProbe: (() -> Boolean)?,
            timeoutMillis: Long,
        ): Boolean {
            require(timeoutMillis > 0) { "Startup timeout must be positive" }
            if (process.waitFor(150, TimeUnit.MILLISECONDS) || !process.isAlive || !isCurrent(operation)) {
                return false
            }
            throwIfInterrupted()
            if (readinessProbe == null) return true
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
            while (true) {
                if (!isCurrent(operation) || !process.isAlive) return false
                val ready = readinessProbe()
                throwIfInterrupted()
                if (ready) return process.isAlive && isCurrent(operation)
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return false
                LockSupport.parkNanos(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(50)))
                if (Thread.interrupted()) {
                    Thread.currentThread().interrupt()
                    throw InterruptedException("Interrupted while waiting for sing-box readiness")
                }
            }
        }
    }

    fun stop(): State {
        val snapshot = synchronized(lock) {
            if (stopping) {
                return if (stopCleanupComplete) currentState else State.Failed("sing-box shutdown is in progress.")
            }
            stopping = true
            stopCleanupComplete = false
            generation += 1
            val operation = startupOperation
            startupOperation = null
            val processes = LinkedHashMap<Process, Path?>()
            activeProcess?.let { processes[it] = activeConfig }
            operation?.process?.let { processes.putIfAbsent(it, operation.config) }
            pendingProcessCleanup.forEach { (process, config) -> processes.putIfAbsent(process, config) }
            pendingProcessCleanup.clear()
            val deferredConfigs = listOfNotNull(operation?.takeIf { it.process == null }?.config).toSet()
            activeProcess = null
            operation?.process = null
            val configs = (listOfNotNull(activeConfig, operation?.config) + processes.values.filterNotNull()).distinct()
            activeConfig = null
            operation?.config = null
            val exitSignal = activeExitSignal
            activeExitSignal = null
            currentState = State.Stopped
            StopSnapshot(
                processes.map { (process, config) -> ProcessCleanup(process, config) },
                configs,
                deferredConfigs,
                exitSignal,
                generation,
            )
        }

        snapshot.processes.forEach { cleanup -> terminateProcess(cleanup.process, cleanup.config) }
        val retainedConfigs = synchronized(lock) { pendingProcessCleanup.values.filterNotNull().toSet() }
        snapshot.configs
            .filterNot(retainedConfigs::contains)
            .filterNot(snapshot.deferredConfigs::contains)
            .forEach(::deleteConfig)
        synchronized(lock) {
            if (generation == snapshot.generation) {
                if (pendingProcessCleanup.keys.any { it.isAlive }) {
                    currentState = State.Failed("sing-box process did not stop.")
                }
                stopCleanupComplete = true
            }
        }
        // Observers may call stop/start synchronously. Keep the start gate closed until they return.
        snapshot.exitSignal?.cancel(false)
        return synchronized(lock) {
            if (generation == snapshot.generation) {
                stopping = false
                stopCleanupComplete = false
            }
            currentState
        }
    }

    override fun close() {
        stop()
    }

    private fun watchExit(
        process: Process,
        observer: CompletableFuture<Int>,
        exitSignal: CompletableFuture<Int>,
    ) {
        observer.whenComplete { exitCode, exitFailure ->
            val wasActive = synchronized(lock) {
                // A failed observation does not establish that the child has exited.
                val exited = exitFailure == null || !process.isAlive
                if (exited) pendingProcessCleanup.remove(process)?.let(::deleteConfig)
                if (activeProcess !== process || activeExitSignal !== exitSignal) return@synchronized false
                if (exited) {
                    activeProcess = null
                    activeConfig?.let(::deleteConfig)
                    activeConfig = null
                }
                activeExitSignal = null
                val reason = exitCode?.let { "sing-box process exited (exit $it)." }
                    ?: "sing-box process exit could not be observed."
                currentState = State.Failed(reason)
                true
            }
            if (wasActive) {
                if (exitFailure == null) {
                    exitSignal.complete(exitCode)
                } else {
                    exitSignal.completeExceptionally(exitFailure)
                }
            }
        }
    }

    private fun runCheck(input: LaunchConfig, operation: StartupOperation): CheckResult? {
        val config = input.file
        val process = try {
            processStarter(
                configuredProcessBuilder(
                    executable,
                    input.directory,
                    executable.toString(),
                    "check",
                    "-c",
                    input.argument,
                ),
            )
        } catch (error: IOException) {
            throw ValidationLaunchIOException(error)
        }
        if (!attachProcess(operation, process)) {
            terminateProcess(process, config)
            return null
        }
        var stage = "output"
        val timedOut = try {
            captureOutput(process)
            throwIfInterrupted()
            input.deliver(process) { stage = it }
            stage = "wait"
            !process.waitFor(startupTimeoutSeconds, TimeUnit.SECONDS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            terminateProcess(process, config)
            throw error
        } catch (_: IOException) {
            terminateProcess(process, config)
            throw ValidationStageIOException(stage)
        } catch (error: Exception) {
            terminateProcess(process, config)
            throw error
        }
        if (timedOut) terminateProcess(process, config)
        clearStartupProcess(operation, process)
        return if (timedOut) CheckResult(true, null) else CheckResult(false, process.exitValue())
    }

    private fun attachProcess(operation: StartupOperation, process: Process): Boolean = synchronized(lock) {
        if (!isCurrentLocked(operation)) return@synchronized false
        operation.process = process
        true
    }

    private fun clearStartupProcess(operation: StartupOperation, process: Process) {
        synchronized(lock) {
            if (startupOperation === operation && operation.process === process) operation.process = null
        }
    }

    private fun isCurrent(operation: StartupOperation): Boolean = synchronized(lock) {
        isCurrentLocked(operation)
    }

    private fun isCurrentLocked(operation: StartupOperation): Boolean =
        startupOperation === operation && generation == operation.generation && !stopping

    private fun failStartup(operation: StartupOperation, message: String, config: Path? = null): State {
        val (failedState, configToDelete) = synchronized(lock) {
            val configToDelete = config ?: operation.config
            if (isCurrentLocked(operation)) {
                startupOperation = null
                operation.process = null
                operation.config = null
                currentState = State.Failed(message)
            }
            currentState to configToDelete
        }
        configToDelete?.let(::deleteConfigUnlessRetained)
        return failedState
    }

    private fun deleteConfigUnlessRetained(path: Path) {
        val retained = synchronized(lock) { pendingProcessCleanup.containsValue(path) }
        if (!retained) deleteConfig(path)
    }

    private fun terminateProcess(process: Process, config: Path? = null): Boolean {
        if (!process.isAlive) {
            synchronized(lock) { pendingProcessCleanup.remove(process) }
            return true
        }
        var interrupted = Thread.interrupted()
        fun awaitExit() {
            try {
                process.waitFor(shutdownTimeoutSeconds, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                interrupted = true
            } catch (_: Exception) {
                // Continue with forced termination and retain the child if it survives.
            }
        }
        val stopped = try {
            runCatching { process.destroy() }
            awaitExit()
            if (process.isAlive) {
                runCatching { process.destroyForcibly() }
                awaitExit()
            }
            !process.isAlive
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
        synchronized(lock) {
            if (stopped) {
                pendingProcessCleanup.remove(process)
            } else {
                pendingProcessCleanup[process] = config ?: pendingProcessCleanup[process]
                if (!stopping) currentState = State.Failed("sing-box process did not stop.")
            }
        }
        return stopped
    }

    private data class StopSnapshot(
        val processes: List<ProcessCleanup>,
        val configs: List<Path>,
        val deferredConfigs: Set<Path>,
        val exitSignal: CompletableFuture<Int>?,
        val generation: Long,
    )

    private data class ProcessCleanup(val process: Process, val config: Path?)

    data class Availability(
        val supportedOs: Boolean,
        val executablePresent: Boolean,
        val reason: String?,
    ) {
        val canStart: Boolean get() = supportedOs && executablePresent && reason == null
    }

    sealed interface State {
        data object Stopped : State
        data class ProcessRunning(val pid: Long) : State
        data class Failed(val message: String) : State
    }
}

private class StartupOperation(val generation: Long) {
    var process: Process? = null
    var config: Path? = null
}

private data class StartReservation(
    val operation: StartupOperation,
    val staleConfigs: List<Path>,
    val staleExitSignal: CompletableFuture<Int>?,
)

private data class CheckResult(val timedOut: Boolean, val exitCode: Int?)

private class LaunchConfig(val directory: Path, val file: Path?, private val stdin: String?) {
    val argument: String get() = file?.toString() ?: "stdin"

    fun deliver(process: Process, onStage: (String) -> Unit = {}) {
        val bytes = stdin?.toByteArray(StandardCharsets.UTF_8) ?: return
        try {
            onStage("stdin-open")
            process.outputStream.use {
                onStage("stdin-write")
                it.write(bytes)
                onStage("stdin-close")
            }
        } finally {
            bytes.fill(0)
        }
    }
}

private fun captureOutput(process: Process, onLine: (String) -> Unit = {}): Thread =
    drainSingboxOutput(process.inputStream, onLine)

private class ValidationLaunchIOException(val original: IOException) : IOException()
private class ValidationStageIOException(val stage: String) : IOException()

/** Retain only a bounded Windows error code; process errors can contain private paths. */
internal fun safeProcessFailure(error: Exception): String {
    val name = error.javaClass.simpleName
    val code = if (error is IOException) {
        Regex("\\bCreateProcess error=([0-9]{1,5})(?:,|$)").find(error.message.orEmpty())
            ?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..65_535 }
    } else {
        null
    }
    return if (code == null) name else "$name; win32=$code"
}

private fun configuredProcessBuilder(executable: Path, workingDirectory: Path, vararg command: String): ProcessBuilder {
    val builder = ProcessBuilder(parentBoundCommand(command.toList()))
        .directory(workingDirectory.toAbsolutePath().normalize().toFile())
        .redirectErrorStream(true)
    if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
        val libraryDirectory = executable.parent?.toAbsolutePath()?.normalize()?.toString()
        if (libraryDirectory != null) {
            val environment = builder.environment()
            val previous = environment["LD_LIBRARY_PATH"].orEmpty()
                .split(File.pathSeparatorChar)
                .filter(String::isNotBlank)
            environment["LD_LIBRARY_PATH"] = (listOf(libraryDirectory) + previous)
                .distinct()
                .joinToString(File.pathSeparator)
        }
    }
    return builder
}

private fun throwIfInterrupted() {
    if (Thread.currentThread().isInterrupted) throw InterruptedException("sing-box startup interrupted")
}
private fun writePrivateConfig(json: String, directory: Path): Path {
    val privateDirectory = directory.toAbsolutePath().normalize()
    Files.createDirectories(privateDirectory)
    val config = Files.createTempFile(privateDirectory, "singbox-", ".json")
    try {
        try {
            Files.setPosixFilePermissions(
                config,
                EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
        } catch (_: UnsupportedOperationException) {
            // Windows ACLs inherit from the caller-provided private app-data directory.
        }
        Files.writeString(config, json, StandardCharsets.UTF_8)
        return config
    } catch (error: Exception) {
        deleteConfig(config)
        throw error
    }
}

private fun deleteConfig(path: Path) {
    runCatching { Files.deleteIfExists(path) }
}

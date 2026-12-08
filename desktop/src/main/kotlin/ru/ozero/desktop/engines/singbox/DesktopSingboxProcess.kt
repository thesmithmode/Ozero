package ru.ozero.desktop.engines.singbox

import java.io.File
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
import ru.ozero.desktop.settings.DesktopEngineOutputLogger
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
    private var stopping = false

    fun state(): State = currentState

    fun exitSignal(): CompletionStage<Int>? = synchronized(lock) {
        activeExitSignal?.minimalCompletionStage()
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
    ): State = startupCoordinator.start(
        configJson,
        privateDataDirectory,
        readinessProbe,
        readinessTimeoutMillis,
    )

    private val startupCoordinator = StartupCoordinator()

    private inner class StartupCoordinator {
        fun start(
            configJson: String,
            privateDataDirectory: Path,
            readinessProbe: (() -> Boolean)?,
            readinessTimeoutMillis: Long,
        ): State {
            val reservation = reserveStart() ?: return currentStateSnapshot()
            reservation.staleExitSignal?.cancel(false)
            reservation.staleConfig?.let(::deleteConfig)
            return startReserved(
                reservation.operation,
                configJson,
                privateDataDirectory,
                readinessProbe,
                readinessTimeoutMillis,
            )
        }

        private fun reserveStart(): StartReservation? = synchronized(lock) {
            if (stopping || startupOperation != null || activeProcess?.isAlive == true) return@synchronized null
            generation += 1
            val staleConfig = activeConfig
            activeConfig = null
            activeProcess = null
            val staleExitSignal = activeExitSignal
            activeExitSignal = null
            val operation = StartupOperation(generation).also {
                startupOperation = it
                currentState = State.Stopped
            }
            StartReservation(operation, staleConfig, staleExitSignal)
        }

        private fun startReserved(
            operation: StartupOperation,
            configJson: String,
            privateDataDirectory: Path,
            readinessProbe: (() -> Boolean)?,
            readinessTimeoutMillis: Long,
        ): State {
            val availability = availability()
            if (!availability.canStart) return failStartup(operation, availability.reason ?: "sing-box is unavailable.")
            val config = prepareConfig(operation, configJson, privateDataDirectory) ?: return currentStateSnapshot()
            if (!validateConfig(operation, config)) return currentStateSnapshot()
            val process = launchProcess(operation, config, privateDataDirectory) ?: return currentStateSnapshot()
            return activateProcess(operation, process, config, readinessProbe, readinessTimeoutMillis)
        }

        private fun prepareConfig(operation: StartupOperation, configJson: String, privateDataDirectory: Path): Path? {
            if (configJson.isBlank()) {
                failStartup(operation, "sing-box configuration is empty.")
                return null
            }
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

        private fun validateConfig(operation: StartupOperation, config: Path): Boolean {
            val check = try {
                runCheck(config, operation)
            } catch (error: Exception) {
                failStartup(operation, "Could not validate config (${error.javaClass.simpleName}).", config)
                return false
            }
            if (!isCurrent(operation)) {
                deleteConfig(config)
                return false
            }
            if (check == null) return false
            if (check.timedOut || check.exitCode != 0) {
                val reason = if (check.timedOut) "validation timed out" else "config rejected (exit ${check.exitCode})"
                failStartup(operation, "sing-box $reason.", config)
                return false
            }
            return true
        }

        private fun launchProcess(operation: StartupOperation, config: Path, privateDataDirectory: Path): Process? {
            val process = try {
                processStarter(
                    configuredProcessBuilder(
                        privateDataDirectory,
                        executable.toString(),
                        "run",
                        "-c",
                        config.toString(),
                    ),
                )
            } catch (error: Exception) {
                failStartup(operation, "Could not start sing-box (${error.javaClass.simpleName}).", config)
                return null
            }
            if (!attachProcess(operation, process)) {
                terminateProcess(process)
                deleteConfig(config)
                return null
            }
            captureOutput(process)
            return process
        }

        private fun activateProcess(
            operation: StartupOperation,
            process: Process,
            config: Path,
            readinessProbe: (() -> Boolean)?,
            readinessTimeoutMillis: Long,
        ): State {
            val ready = try {
                awaitReadiness(operation, process, readinessProbe, readinessTimeoutMillis)
            } catch (error: Exception) {
                terminateProcess(process)
                failStartup(operation, "Could not start sing-box (${error.javaClass.simpleName}).", config)
                return currentStateSnapshot()
            }
            if (!ready) {
                val exitCode = runCatching { process.exitValue() }.getOrNull()
                terminateProcess(process)
                failStartup(
                    operation,
                    if (exitCode != null) {
                        "sing-box exited during startup (exit $exitCode)."
                    } else {
                        "sing-box did not become ready before startup timed out."
                    },
                    config,
                )
                return currentStateSnapshot()
            }

            val exitSignal = CompletableFuture<Int>()
            val started = synchronized(lock) {
                if (startupOperation !== operation || generation != operation.generation || stopping) {
                    false
                } else {
                    operation.process = null
                    operation.config = null
                    startupOperation = null
                    activeProcess = process
                    activeConfig = config
                    activeExitSignal = exitSignal
                    currentState = State.ProcessRunning(process.pid())
                    true
                }
            }
            if (!started) {
                terminateProcess(process)
                deleteConfig(config)
                return currentStateSnapshot()
            }
            watchExit(process, exitSignal)
            return currentStateSnapshot()
        }

        private fun awaitReadiness(
            operation: StartupOperation,
            process: Process,
            readinessProbe: (() -> Boolean)?,
            timeoutMillis: Long,
        ): Boolean {
            require(timeoutMillis > 0) { "Startup timeout must be positive" }
            if (readinessProbe == null) {
                return !process.waitFor(150, TimeUnit.MILLISECONDS) && process.isAlive && isCurrent(operation)
            }
            if (process.waitFor(150, TimeUnit.MILLISECONDS) || !process.isAlive || !isCurrent(operation)) {
                return false
            }
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
            while (true) {
                if (!isCurrent(operation) || !process.isAlive) return false
                if (readinessProbe()) return process.isAlive && isCurrent(operation)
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
            if (stopping) return currentState
            stopping = true
            generation += 1
            val operation = startupOperation
            startupOperation = null
            val process = activeProcess ?: operation?.process
            activeProcess = null
            operation?.process = null
            val configs = listOfNotNull(activeConfig, operation?.config).distinct()
            activeConfig = null
            operation?.config = null
            val exitSignal = activeExitSignal
            activeExitSignal = null
            currentState = State.Stopped
            StopSnapshot(process, configs, exitSignal, generation)
        }

        snapshot.exitSignal?.cancel(false)
        snapshot.process?.let(::terminateProcess)
        snapshot.configs.forEach(::deleteConfig)
        return synchronized(lock) {
            if (generation == snapshot.generation) {
                stopping = false
                if (snapshot.process?.isAlive == true) currentState = State.Failed("sing-box process did not stop.")
            }
            currentState
        }
    }

    override fun close() {
        stop()
    }

    private fun watchExit(process: Process, exitSignal: CompletableFuture<Int>) {
        process.onExit().whenComplete { exitedProcess, exitFailure ->
            val wasActive = synchronized(lock) {
                if (activeProcess !== process || activeExitSignal !== exitSignal) {
                    false
                } else {
                    activeProcess = null
                    activeConfig?.let(::deleteConfig)
                    activeConfig = null
                    activeExitSignal = null
                    val exitCode = if (exitFailure == null) exitedProcess.exitValue() else null
                    val reason = exitCode?.let { "sing-box process exited (exit $it)." }
                        ?: "sing-box process exit could not be observed."
                    currentState = State.Failed(reason)
                    true
                }
            }

            if (wasActive) {
                if (exitFailure == null) {
                    exitSignal.complete(exitedProcess.exitValue())
                } else {
                    exitSignal.completeExceptionally(exitFailure)
                }
            }
        }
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

    private fun runCheck(config: Path, operation: StartupOperation): CheckResult? {
        val process = processStarter(
            configuredProcessBuilder(
                config.parent,
                executable.toString(),
                "check",
                "-c",
                config.toString(),
            ),
        )
        if (!attachProcess(operation, process)) {
            terminateProcess(process)
            return null
        }
        captureOutput(process)
        val timedOut = try {
            !process.waitFor(startupTimeoutSeconds, TimeUnit.SECONDS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            terminateProcess(process)
            throw error
        }
        if (timedOut) terminateProcess(process)
        clearStartupProcess(operation, process)
        return if (timedOut) CheckResult(true, null) else CheckResult(false, process.exitValue())
    }

    private fun attachConfig(operation: StartupOperation, config: Path): Boolean = synchronized(lock) {
        if (startupOperation !== operation || generation != operation.generation || stopping) return@synchronized false
        operation.config = config
        true
    }

    private fun attachProcess(operation: StartupOperation, process: Process): Boolean = synchronized(lock) {
        if (startupOperation !== operation || generation != operation.generation || stopping) return@synchronized false
        operation.process = process
        true
    }

    private fun clearStartupProcess(operation: StartupOperation, process: Process) {
        synchronized(lock) {
            if (startupOperation === operation && operation.process === process) operation.process = null
        }
    }

    private fun isCurrent(operation: StartupOperation): Boolean = synchronized(lock) {
        startupOperation === operation && generation == operation.generation && !stopping
    }

    private fun failStartup(operation: StartupOperation, message: String, config: Path? = null): State {
        val (failedState, configToDelete) = synchronized(lock) {
            val configToDelete = config ?: operation.config
            if (startupOperation === operation && generation == operation.generation && !stopping) {
                startupOperation = null
                operation.process = null
                operation.config = null
                currentState = State.Failed(message)
            }
            currentState to configToDelete
        }
        configToDelete?.let(::deleteConfig)
        return failedState
    }

    private fun currentStateSnapshot(): State = synchronized(lock) { currentState }

    private fun terminateProcess(process: Process) {
        if (!process.isAlive) return
        runCatching { process.destroy() }
        if (!runCatching { process.waitFor(shutdownTimeoutSeconds, TimeUnit.SECONDS) }.getOrDefault(false)) {
            runCatching { process.destroyForcibly() }
            runCatching { process.waitFor(shutdownTimeoutSeconds, TimeUnit.SECONDS) }
        }
    }

    private class StartupOperation(val generation: Long) {
        var process: Process? = null
        var config: Path? = null
    }

    private data class StartReservation(
        val operation: StartupOperation,
        val staleConfig: Path?,
        val staleExitSignal: CompletableFuture<Int>?,
    )

    private data class StopSnapshot(
        val process: Process?,
        val configs: List<Path>,
        val exitSignal: CompletableFuture<Int>?,
        val generation: Long,
    )

    private fun captureOutput(process: Process) {
        DesktopEngineOutputLogger("sing-box").drain(process.inputStream)
    }

    private fun configuredProcessBuilder(workingDirectory: Path, vararg command: String): ProcessBuilder {
        val builder = ProcessBuilder(*parentBoundCommand(command.toList()).toTypedArray())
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

    private fun deleteConfig(path: Path) {
        runCatching { Files.deleteIfExists(path) }
    }

    private data class CheckResult(val timedOut: Boolean, val exitCode: Int?)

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

package ru.ozero.desktop.engines.singbox

import java.io.File
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit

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
) : AutoCloseable {
    private val executable: Path = executable.toAbsolutePath().normalize()
    private val lock = Any()

    @Volatile private var activeProcess: Process? = null

    @Volatile private var activeConfig: Path? = null

    @Volatile private var currentState: State = State.Stopped
    private var activeExitSignal: CompletableFuture<Int>? = null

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
    fun start(configJson: String, privateDataDirectory: Path): State {
        var exitSignalToCancel: CompletableFuture<Int>? = null
        return try {
            synchronized(lock) {
                if (activeProcess?.isAlive == true) return@synchronized currentState
                exitSignalToCancel = stopLocked()
                if (activeProcess?.isAlive == true) return@synchronized currentState

                val availability = availability()
                if (!availability.canStart) {
                    return@synchronized fail(availability.reason ?: "sing-box is unavailable.")
                }
                if (configJson.isBlank()) return@synchronized fail("sing-box configuration is empty.")

                val config = try {
                    writePrivateConfig(configJson, privateDataDirectory)
                } catch (error: Exception) {
                    return@synchronized fail("Could not create config (${error.javaClass.simpleName}).")
                }

                val check = try {
                    runCheck(config)
                } catch (error: Exception) {
                    deleteConfig(config)
                    return@synchronized fail("Could not validate config (${error.javaClass.simpleName}).")
                }
                if (check.timedOut || check.exitCode != 0) {
                    deleteConfig(config)
                    val reason =
                        if (check.timedOut) "validation timed out" else "config rejected (exit ${check.exitCode})"
                    return@synchronized fail("sing-box $reason.")
                }

                val process = try {
                    configuredProcessBuilder(
                        privateDataDirectory,
                        executable.toString(),
                        "run",
                        "-c",
                        config.toString(),
                    ).start()
                } catch (error: Exception) {
                    deleteConfig(config)
                    return@synchronized fail("Could not start sing-box (${error.javaClass.simpleName}).")
                }
                drainWithoutLogging(process)

                if (process.waitFor(150, TimeUnit.MILLISECONDS) || !process.isAlive) {
                    val exitCode = runCatching { process.exitValue() }.getOrNull()
                    deleteConfig(config)
                    return@synchronized fail("sing-box exited during startup${exitCode?.let { " (exit $it)" } ?: ""}.")
                }

                val exitSignal = CompletableFuture<Int>()
                activeProcess = process
                activeConfig = config
                activeExitSignal = exitSignal
                currentState = State.ProcessRunning(process.pid())
                watchExit(process, exitSignal)
                currentState
            }
        } finally {
            exitSignalToCancel?.cancel(false)
        }
    }

    fun stop(): State {
        var exitSignalToCancel: CompletableFuture<Int>? = null
        return try {
            synchronized(lock) {
                exitSignalToCancel = stopLocked()
                currentState
            }
        } finally {
            exitSignalToCancel?.cancel(false)
        }
    }

    override fun close() {
        stop()
    }

    private fun stopLocked(): CompletableFuture<Int>? {
        val process = activeProcess
        if (process?.isAlive == true) {
            process.destroy()
            if (!process.waitFor(shutdownTimeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                process.waitFor(shutdownTimeoutSeconds, TimeUnit.SECONDS)
            }
        }
        if (process?.isAlive == true) {
            currentState = State.Failed("sing-box process did not stop.")
            return null
        }
        activeProcess = null
        activeConfig?.let(::deleteConfig)
        activeConfig = null
        val exitSignal = activeExitSignal
        activeExitSignal = null
        currentState = State.Stopped
        return exitSignal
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

    private fun runCheck(config: Path): CheckResult {
        val process = configuredProcessBuilder(
            config.parent,
            executable.toString(),
            "check",
            "-c",
            config.toString(),
        ).start()
        drainWithoutLogging(process)
        if (!process.waitFor(startupTimeoutSeconds, TimeUnit.SECONDS)) {
            process.destroy()
            if (!process.waitFor(shutdownTimeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                process.waitFor(shutdownTimeoutSeconds, TimeUnit.SECONDS)
            }
            return CheckResult(true, null)
        }
        return CheckResult(false, process.exitValue())
    }

    private fun drainWithoutLogging(process: Process) {
        Thread({
            process.inputStream.use { it.copyTo(OutputStream.nullOutputStream()) }
        }, "ozero-singbox-output").apply {
            isDaemon = true
            start()
        }
    }

    private fun configuredProcessBuilder(workingDirectory: Path, vararg command: String): ProcessBuilder {
        val builder = ProcessBuilder(*command)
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

    private fun fail(message: String): State.Failed {
        return State.Failed(message).also { currentState = it }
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

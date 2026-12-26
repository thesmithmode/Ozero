package ru.ozero.desktop.engines.byedpi

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.requireTrustedLinuxExecutable
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease
import ru.ozero.desktop.vpn.linux.observeLinuxHelperExit

/** Launches the root-owned marked CIADPI build through the lease-based Linux helper. */
internal class LinuxByeDpiProcessLauncher(
    private val runtimePath: Path = Path.of(BYEDPI_RUNTIME),
    private val helper: LinuxByeDpiHelper = SystemLinuxByeDpiHelper,
    private val processAlive: (Long) -> Boolean = LinuxByeDpiProcessLauncher::isProcessAlive,
) : ByeDpiProcessLauncher {
    fun cancelPendingStart(): Boolean = runCatching {
        helper.cancelPendingStart(CANCEL_TIMEOUT_MILLIS)
    }.getOrDefault(false)

    override fun start(executable: Path, port: Int, arguments: List<String>): ByeDpiManagedProcess {
        check(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Linux ByeDPI launcher can only run on Linux"
        }
        require(port in MIN_PORT..MAX_PORT)
        verifyBundledExecutable(executable)

        val leaseId = UUID.randomUUID().toString()
        var lease: LinuxHelperSessionLease? = null
        var pending: ByeDpiProcessOwner? = null
        try {
            lease = helper.start(
                leaseId,
                JSONObject(serializeRequest(port, arguments)),
                READY_TIMEOUT_SECONDS * 1_000,
                onCleanupFailed = { pending = pendingCleanup(leaseId) },
            )
            val pid = lease.ready.pid
                ?: throw IOException("Linux ByeDPI helper returned no process identity")
            if (lease.ready.ready != "READY $pid" || !processAlive(pid) || lease.exitSignal.isDone) {
                throw IOException("Linux ByeDPI helper exited or returned invalid readiness metadata")
            }
            return LinuxManagedByeDpiProcess(lease, pid, processAlive)
        } catch (failure: Throwable) {
            lease?.let { activeLease ->
                runCatching { activeLease.stop(CANCEL_TIMEOUT_MILLIS) }
                    .onFailure { cleanupFailure ->
                        if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
                        pending = pendingCleanup(leaseId)
                    }
            }
            pending?.let { owner ->
                throw ByeDpiLaunchException(
                    "Linux ByeDPI startup failed; lease cleanup must be retried", failure, owner,
                )
            }
            if (failure is IOException) throw failure
            throw IOException("Could not start the Linux ByeDPI process", failure)
        }
    }

    // No trustworthy PID or READY state exists yet. Retain only the exact broker
    // lease cleanup capability; never represent it as a running process.
    private fun pendingCleanup(leaseId: String): ByeDpiProcessOwner = ByeDpiProcessOwner { timeout ->
        helper.stop(leaseId, maxOf(timeout, CANCEL_TIMEOUT_MILLIS))
        true
    }

    private fun verifyBundledExecutable(executable: Path) {
        require(Files.isRegularFile(executable, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(executable)) {
            "Bundled ByeDPI executable is unavailable"
        }
        val bundledDigest = sha256(executable)
        val installedDigest = sha256(runtimePath)
        require(bundledDigest == installedDigest) {
            "Installed ByeDPI runtime does not match the bundled build"
        }
    }

    companion object {
        private const val PROTOCOL_VERSION = 1
        private const val CANCEL_TIMEOUT_MILLIS = 120_000L
        private const val SETPRIV = "/usr/bin/setpriv"
        private const val BYEDPI_RUNTIME = "/usr/libexec/ozero/ciadpi"
        private const val BYEDPI_VERSION = "0.17.3"
        private const val SOURCE_COMMIT = "7efde1b1296eaaa187b70e951894dde17527489c"
        private const val PATCH_SHA256 = "1a9c8e1ca332c086e0e6ac84c956881678611f96f66fff53430f6bcabb7e6ef7"
        private const val SOCKET_MARK = 438
        private const val MIN_PORT = 1024
        private const val MAX_PORT = 65535
        private const val READY_TIMEOUT_SECONDS = 120L

        fun isAvailable(): Boolean = listOf(
            Path.of(SETPRIV),
            Path.of(BYEDPI_RUNTIME),
        ).all(::isTrustedExecutable) &&
            LinuxHelperSessionBroker.isAvailable()

        internal fun isProcessAlive(pid: Long): Boolean = try {
            ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught(
                "ByeDPI",
                "Check whether ByeDPI process is running",
                failure,
            )
            false
        }

        private fun isTrustedExecutable(path: Path): Boolean {
            return try {
                requireTrustedLinuxExecutable(path)
                true
            } catch (_: IllegalArgumentException) {
                false
            } catch (failure: Exception) {
                DesktopApplicationExceptionLogging.recordCaught(
                    "ByeDPI",
                    "Check ByeDPI executable permissions",
                    failure,
                )
                false
            }
        }

        private fun sha256(path: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path).use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > 0) digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        internal fun serializeRequest(port: Int, arguments: List<String>): String = JSONObject()
            .put("version", PROTOCOL_VERSION)
            .put("mode", "byedpi")
            .put("runtimeVersion", BYEDPI_VERSION)
            .put("sourceCommit", SOURCE_COMMIT)
            .put("patchSha256", PATCH_SHA256)
            .put("socketMark", SOCKET_MARK)
            .put("listenPort", port)
            .put("arguments", JSONArray(arguments))
            .toString()
    }
}

internal interface LinuxByeDpiHelper {
    fun cancelPendingStart(timeoutMillis: Long): Boolean

    fun start(
        leaseId: String,
        payload: JSONObject,
        timeoutMillis: Long,
        onCleanupFailed: (String) -> Unit,
    ): LinuxHelperSessionLease

    fun stop(leaseId: String, timeoutMillis: Long)
}

private object SystemLinuxByeDpiHelper : LinuxByeDpiHelper {
    override fun cancelPendingStart(timeoutMillis: Long): Boolean =
        LinuxHelperSessionBroker.cancelPendingStartsAsync(setOf("byedpi"), timeoutMillis)

    override fun start(
        leaseId: String,
        payload: JSONObject,
        timeoutMillis: Long,
        onCleanupFailed: (String) -> Unit,
    ): LinuxHelperSessionLease = LinuxHelperSessionBroker.start(leaseId, payload, timeoutMillis, onCleanupFailed)

    override fun stop(leaseId: String, timeoutMillis: Long) = LinuxHelperSessionBroker.stop(leaseId, timeoutMillis)
}

private class LinuxManagedByeDpiProcess(
    private val lease: LinuxHelperSessionLease,
    override val pid: Long,
    private val processAlive: (Long) -> Boolean,
) : ByeDpiManagedProcess {
    override val linuxHelperLeaseId: String get() = lease.leaseId
    override val exitSignal = lease.exitSignal

    override fun observeExit(action: (Int?, Throwable?) -> Unit) = observeLinuxHelperExit(lease.exitSignal, action)

    override fun isAlive(): Boolean = !exitSignal.isDone && processAlive(pid)

    override fun drainOutputWithoutLogging() = Unit

    override fun terminate(timeoutMillis: Long): Boolean {
        try {
            lease.stop(maxOf(timeoutMillis, 120_000L))
            return true
        } catch (failure: LinuxHelperBrokerException) {
            throw IOException("Could not stop the Linux ByeDPI helper lease", failure)
        }
    }
}

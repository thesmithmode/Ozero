package ru.ozero.singboxconfig

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import ru.ozero.singboxfmt.LocalProxyBean
import java.io.File

class PsiphonWorkspace(val directory: File, val executable: File)

class PsiphonSession(
    private val stage: () -> PsiphonWorkspace,
    private val verify: suspend (Int) -> Boolean,
    private val launch: (PsiphonWorkspace) -> Process,
    private val forceStop: (Process) -> Unit = { it.destroyForcibly() },
    private val startupTimeoutMs: Long = 60_000,
) : LocalProxySession {
    private val lock = Any()
    private var generation = 0L
    private var starting = false
    private var startFinished: CompletableDeferred<Unit>? = null
    private var stopFinished: CompletableDeferred<Result<Unit>>? = null
    private var child: Process? = null
    private var workspace: PsiphonWorkspace? = null
    @Volatile private var selectedPort = 0
    override val port: Int get() = selectedPort

    override suspend fun start(bean: LocalProxyBean): Int {
        require(bean.protocol == "psiphon" && bean.isValid())
        val config = JSONObject().put("PropagationChannelId", bean.propagationChannelId)
            .put("SponsorId", bean.sponsorId).put("TargetServerEntry", bean.targetServerEntry)
            .put("EgressRegion", bean.egressRegion).toString()
        val finished = CompletableDeferred<Unit>()
        val ticket = synchronized(lock) {
            check(!starting && child == null && stopFinished == null)
            starting = true
            startFinished = finished
            ++generation
        }
        try {
            return withContext(Dispatchers.IO) {
                val staged = stage()
                synchronized(lock) {
                    if (ticket != generation) {
                        staged.directory.deleteRecursively()
                        error("Psiphon start cancelled")
                    }
                    workspace = staged
                }
                val process = launch(staged)
                synchronized(lock) {
                    if (ticket != generation) {
                        child = process
                        workspace = staged
                        error("Psiphon start cancelled")
                    }
                    child = process
                }
                process.outputStream.write((config + "\n").toByteArray(Charsets.UTF_8))
                process.outputStream.flush()
                val result = withTimeoutOrNull(startupTimeoutMs) {
                    val buffer = StringBuilder()
                    while (true) {
                        if (!process.running()) error("Psiphon exited during startup")
                        while (process.inputStream.available() > 0) {
                            val c = process.inputStream.read()
                            if (c < 0) error("Psiphon exited during startup")
                            if (c == 10) {
                                val match = Regex("PSIPHON ([1-9][0-9]{0,4})").matchEntire(buffer.toString())
                                val value = match?.groupValues?.get(1)?.toIntOrNull()
                                check(value != null && value in 1..65535) { "Psiphon startup failed" }
                                return@withTimeoutOrNull value
                            }
                            check(buffer.length < 32) { "Psiphon startup failed" }
                            buffer.append(c.toChar())
                        }
                        delay(20)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    0
                } ?: error("Psiphon startup timed out")
                synchronized(lock) {
                    check(ticket == generation && process.running()) { "Psiphon startup failed" }
                    selectedPort = result
                    starting = false
                }
                result
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) { stopOwned(ticket) }
            throw failure
        } finally {
            finished.complete(Unit)
            synchronized(lock) {
                if (startFinished === finished) startFinished = null
            }
        }
    }

    override fun isReady(): Boolean = synchronized(lock) { selectedPort != 0 && child?.running() == true }

    override suspend fun verifyRoute(socksPort: Int): Boolean =
        socksPort in 1..65535 && isReady() && verify(socksPort) && isReady()

    override suspend fun stop() = stopOwned(null)

    private suspend fun stopOwned(ticket: Long?) = withContext(Dispatchers.IO + NonCancellable) {
        var owner = false
        var owned = Triple<Process?, PsiphonWorkspace?, CompletableDeferred<Unit>?>(null, null, null)
        val completion = synchronized(lock) {
            if (ticket != null && ticket != generation) return@withContext
            stopFinished ?: CompletableDeferred<Result<Unit>>().also {
                owner = true
                stopFinished = it
                generation++
                starting = true
                selectedPort = 0
                owned = Triple(child, workspace, startFinished)
                child = null
                workspace = null
                startFinished = null
            }
        }
        if (!owner) {
            completion.await().getOrThrow()
            return@withContext
        }
        var result: Result<Unit> = Result.success(Unit)
        try {
            while (true) {
                try {
                    owned.first?.let { terminate(it) }
                } catch (failure: Throwable) {
                    synchronized(lock) {
                        child = owned.first
                        workspace = owned.second
                    }
                    throw failure
                }
                owned.second?.directory?.deleteRecursively()
                if (ticket == null) owned.third?.await()
                owned = synchronized(lock) {
                    val late = Triple(child, workspace, null)
                    child = null
                    workspace = null
                    late
                }
                if (owned.first == null) break
            }
        } catch (failure: Throwable) {
            result = Result.failure(failure)
            throw failure
        } finally {
            synchronized(lock) {
                starting = false
                stopFinished = null
                completion.complete(result)
            }
        }
    }

    private suspend fun terminate(process: Process) {
        runCatching { process.outputStream.close() }
        if (!process.running()) return
        process.destroy()
        if (!process.awaitExit()) {
            forceStop(process)
            check(process.awaitExit()) { "Psiphon process did not stop" }
        }
    }

    private suspend fun Process.awaitExit(): Boolean {
        repeat(20) {
            if (!running()) return true
            delay(25)
        }
        return !running()
    }

    private fun Process.running(): Boolean = try {
        exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    }
}

fun clearPsiphonProxyEnvironment(environment: MutableMap<String, String>) {
    environment.keys.removeAll { it.endsWith("_proxy", ignoreCase = true) }
}

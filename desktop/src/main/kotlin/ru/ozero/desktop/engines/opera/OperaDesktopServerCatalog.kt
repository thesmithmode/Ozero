package ru.ozero.desktop.engines.opera

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import ru.ozero.desktop.settings.parentBoundCommand
import ru.ozero.desktop.settings.startParentBoundProcess

data class OperaDesktopServer(
    val countryCode: String,
    val countryName: String,
    val host: String,
    val ipAddress: String,
    val port: Int,
) {
    val address: String get() = "$ipAddress:$port"
    val selection: String get() = "$host,$address"
}

internal class OperaCatalogCleanupTimeoutException(
    val runtimeMayStillBeActive: Boolean,
) : IOException("Opera server listing process did not stop in time")

data class OperaDesktopServerListState(
    val region: String? = null,
    val loading: Boolean = false,
    val servers: List<OperaDesktopServer> = emptyList(),
    val failed: Boolean = false,
)

/** Queries the pinned Opera runtime's supported server listing command. */
class OperaDesktopServerCatalog(
    private val binary: File,
    private val workDir: File,
    private val timeoutMs: Long = 45_000L,
    private val processLauncher: (ProcessBuilder) -> Process = ::startParentBoundProcess,
) {
    suspend fun list(region: OperaDesktopRegion): List<OperaDesktopServer> =
        runInterruptible(Dispatchers.IO) { listBlocking(region) }

    private fun listBlocking(region: OperaDesktopRegion): List<OperaDesktopServer> {
        require(binary.isFile) { "Opera binary unavailable" }
        val invocationDir = createInvocationDirectory()
        val process = try {
            launch(region, invocationDir)
        } catch (failure: Exception) {
            invocationDir.deleteRecursively()
            throw failure
        }
        val rows = mutableListOf<OperaDesktopServer>()
        val readerFailure = AtomicReference<Throwable?>(null)
        val reader = startReader(process, rows, readerFailure)
        try {
            awaitListing(process, reader, readerFailure)
        } finally {
            cleanup(process, reader, invocationDir)
        }
        return rows.distinctBy { it.selection }.sortedBy { it.host }
    }

    private fun createInvocationDirectory(): File {
        check(workDir.isDirectory || workDir.mkdirs()) { "Opera server check directory unavailable" }
        return File(workDir, "scan-${System.nanoTime()}").apply {
            check(mkdirs()) { "Opera server check directory unavailable" }
        }
    }

    private fun launch(region: OperaDesktopRegion, invocationDir: File): Process {
        val command = listOf(
            binary.absolutePath,
            "-list-proxies",
            "-country", region.name,
            "-timeout", "10s",
            "-init-retries", "1",
            "-verbosity", "60",
        )
        return ProcessBuilder(parentBoundCommand(command))
            .directory(invocationDir)
            .redirectErrorStream(true)
            .let(processLauncher)
    }

    private fun startReader(
        process: Process,
        rows: MutableList<OperaDesktopServer>,
        readerFailure: AtomicReference<Throwable?>,
    ): Thread = Thread({
        try {
            readOutput(process, rows)
        } catch (failure: Throwable) {
            readerFailure.set(failure)
            process.destroyForcibly()
        }
    }, "opera-desktop-server-catalog-reader").apply {
        isDaemon = true
        start()
    }

    private fun awaitListing(
        process: Process,
        reader: Thread,
        readerFailure: AtomicReference<Throwable?>,
    ) {
        check(process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) { "Opera server check timed out" }
        reader.join(1_000L)
        check(!reader.isAlive) { "Opera server check output did not close" }
        readerFailure.get()?.let { throw IOException("Opera server listing output rejected", it) }
        check(process.exitValue() == 0) { "Opera server check failed" }
    }

    private fun cleanup(process: Process, reader: Thread, invocationDir: File) {
        val descendants = runCatching { process.toHandle().descendants().toList() }.getOrDefault(emptyList())
        descendants.forEach { runCatching { it.destroyForcibly() } }
        if (process.isAlive) process.destroyForcibly()
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        reader.interrupt()

        val deadline = System.nanoTime() + CLEANUP_TIMEOUT_NANOS
        var interrupted = awaitProcessTree(process, descendants, deadline)
        val readerResult = awaitReader(reader, deadline)
        val readerTimedOut = readerResult.stillAlive
        interrupted = interrupted || readerResult.interrupted
        try {
            if (!process.isAlive && descendants.none { it.isAlive }) invocationDir.deleteRecursively()
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
        if (readerTimedOut) throw OperaCatalogCleanupTimeoutException(runtimeMayStillBeActive = false)
    }

    private fun awaitProcessTree(
        process: Process,
        descendants: List<ProcessHandle>,
        deadline: Long,
    ): Boolean {
        var interrupted = false
        while (process.isAlive || descendants.any { it.isAlive }) {
            val remainingNanos = deadline - System.nanoTime()
            if (remainingNanos <= 0L) {
                throw OperaCatalogCleanupTimeoutException(runtimeMayStillBeActive = true)
            }
            try {
                waitBriefly(process, remainingNanos)
            } catch (_: InterruptedException) {
                interrupted = true
                stopProcessTree(process, descendants)
            }
        }
        return interrupted
    }

    @Throws(InterruptedException::class)
    private fun waitBriefly(process: Process, remainingNanos: Long) {
        if (process.isAlive) {
            process.waitFor(remainingNanos.coerceAtMost(100_000_000L), TimeUnit.NANOSECONDS)
        } else {
            Thread.sleep(25L)
        }
    }

    private fun awaitReader(reader: Thread, deadline: Long): ReaderWaitResult {
        var interrupted = false
        while (reader.isAlive && System.nanoTime() < deadline) {
            try {
                val remainingNanos = deadline - System.nanoTime()
                val remainingMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)
                reader.join(remainingMillis)
            } catch (_: InterruptedException) {
                interrupted = true
                reader.interrupt()
            }
        }
        return ReaderWaitResult(interrupted = interrupted, stillAlive = reader.isAlive)
    }

    private fun stopProcessTree(process: Process, descendants: List<ProcessHandle>) {
        process.destroyForcibly()
        descendants.forEach { runCatching { it.destroyForcibly() } }
    }

    private data class ReaderWaitResult(val interrupted: Boolean, val stillAlive: Boolean)

    private fun readOutput(process: Process, rows: MutableList<OperaDesktopServer>) {
        process.inputStream.use { input ->
            var totalBytes = 0
            var readingCsv = false
            var dataRows = 0
            val line = ByteArrayOutputStream()
            fun acceptLine() {
                val value = line.toByteArray().toString(Charsets.UTF_8).removeSuffix("\r")
                line.reset()
                if (!readingCsv) {
                    readingCsv = value.startsWith(CSV_HEADER)
                } else {
                    dataRows++
                    check(dataRows <= MAX_ROWS) { "Opera server listing row limit exceeded" }
                    parseServer(value)?.let(rows::add)
                }
            }
            while (true) {
                val byte = input.read()
                if (byte < 0) break
                totalBytes++
                check(totalBytes <= MAX_OUTPUT_BYTES) { "Opera server listing output limit exceeded" }
                if (byte == '\n'.code) {
                    acceptLine()
                } else {
                    check(line.size() < MAX_LINE_BYTES) { "Opera server listing line limit exceeded" }
                    line.write(byte)
                }
            }
            if (line.size() > 0) {
                acceptLine()
            }
        }
    }

    private fun parseServer(line: String): OperaDesktopServer? {
        val fields = parseCsv(line) ?: return null
        if (fields.size < 5) return null
        val port = fields[4].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val ipAddress = fields[3].takeIf { it.isNotBlank() && ADDRESS_HOST.matches(it) } ?: return null
        val candidate = OperaDesktopServer(fields[0], fields[1], fields[2], ipAddress, port)
        return candidate.takeIf { runCatching { OperaServerAddress.parse(it.selection) }.isSuccess }
    }

    private fun parseCsv(line: String): List<String>? {
        val fields = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var index = 0
        while (index < line.length) {
            when (val char = line[index]) {
                '"' -> if (quoted && line.getOrNull(index + 1) == '"') {
                    field.append('"')
                    index++
                } else {
                    quoted = !quoted
                }
                ',' -> if (quoted) {
                    field.append(char)
                } else {
                    fields += field.toString()
                    field.setLength(0)
                }
                else -> field.append(char)
            }
            index++
        }
        if (quoted) return null
        fields += field.toString()
        return fields
    }

    private companion object {
        const val CSV_HEADER = "country_code,country_name,host,ip_address,port"
        const val MAX_OUTPUT_BYTES = 2 * 1024 * 1024
        const val MAX_LINE_BYTES = 16 * 1024
        const val MAX_ROWS = 2_000
        const val CLEANUP_TIMEOUT_NANOS = 5_000_000_000L
        val ADDRESS_HOST = Regex("^[A-Za-z0-9.-]+$")
    }
}

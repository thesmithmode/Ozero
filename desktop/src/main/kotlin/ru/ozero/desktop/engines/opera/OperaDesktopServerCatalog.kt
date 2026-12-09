package ru.ozero.desktop.engines.opera

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Collections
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
    val latencyMs: Long?,
) {
    val address: String get() = "$ipAddress:$port"
    val selection: String get() = "$host,$address"
}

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
) {
    suspend fun list(region: OperaDesktopRegion): List<OperaDesktopServer> =
        runInterruptible(Dispatchers.IO) { listBlocking(region) }

    private fun listBlocking(region: OperaDesktopRegion): List<OperaDesktopServer> {
        check(binary.isFile) { "Opera binary unavailable" }
        check(workDir.isDirectory || workDir.mkdirs()) { "Opera server check directory unavailable" }
        val invocationDir = File(workDir, "scan-${System.nanoTime()}").apply {
            check(mkdirs()) { "Opera server check directory unavailable" }
        }
        val process = try {
            val command = listOf(
                binary.absolutePath,
                "-list-proxies",
                "-country", region.name,
                "-timeout", "10s",
                "-init-retries", "1",
                "-verbosity", "60",
            )
            ProcessBuilder(parentBoundCommand(command))
                .directory(invocationDir)
                .redirectErrorStream(true)
                .let(::startParentBoundProcess)
        } catch (failure: Exception) {
            invocationDir.deleteRecursively()
            throw failure
        }

        val rows = Collections.synchronizedList(mutableListOf<OperaDesktopServer>())
        val readerFailure = AtomicReference<Throwable?>(null)
        val reader = Thread({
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
        var restoreInterrupt = false
        try {
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                throw IOException("Opera server check timed out")
            }
            reader.join(1_000L)
            if (reader.isAlive) throw IOException("Opera server check output did not close")
            if (process.exitValue() != 0) throw IOException("Opera server check failed")
            readerFailure.get()?.let { throw IOException("Opera server listing output rejected", it) }
        } finally {
            if (process.isAlive) process.destroyForcibly()
            reader.interrupt()
            try {
                while (process.isAlive) {
                    try {
                        process.waitFor()
                    } catch (_: InterruptedException) {
                        restoreInterrupt = true
                        process.destroyForcibly()
                    }
                }
                while (reader.isAlive) {
                    try {
                        reader.join()
                    } catch (_: InterruptedException) {
                        restoreInterrupt = true
                        reader.interrupt()
                    }
                }
            } finally {
                invocationDir.deleteRecursively()
                if (restoreInterrupt) Thread.currentThread().interrupt()
            }
        }
        return rows.distinctBy { it.selection }.sortedWith(
            compareBy<OperaDesktopServer>({ it.latencyMs == null }, { it.latencyMs ?: Long.MAX_VALUE }, { it.host }),
        )
    }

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
            if (line.size() > 0) acceptLine()
        }
    }

    private fun parseServer(line: String): OperaDesktopServer? {
        val fields = parseCsv(line) ?: return null
        if (fields.size < 5) return null
        val port = fields[4].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val ipAddress = fields[3].takeIf { it.isNotBlank() && ADDRESS_HOST.matches(it) } ?: return null
        val candidate = OperaDesktopServer(fields[0], fields[1], fields[2], ipAddress, port, latencyMs = null)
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
                ',' -> if (quoted) field.append(char) else {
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
        val ADDRESS_HOST = Regex("^[A-Za-z0-9.-]+$")
    }
}

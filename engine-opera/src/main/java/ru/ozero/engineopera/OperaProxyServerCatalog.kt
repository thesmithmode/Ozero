package ru.ozero.engineopera

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import ru.ozero.enginescore.settings.OperaServerAddress
import java.io.File
import java.io.IOException
import java.util.Collections

data class OperaProxyServer(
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

fun interface OperaProxyServerCatalog {
    suspend fun list(region: OperaRegion): List<OperaProxyServer>
}

class SubprocessOperaProxyServerCatalog(
    private val binary: File,
    private val workDir: File,
    private val timeoutMs: Long = 45_000L,
) : OperaProxyServerCatalog {
    override suspend fun list(region: OperaRegion): List<OperaProxyServer> = runInterruptible(Dispatchers.IO) {
        check(binary.isFile && binary.canExecute()) { "Opera binary unavailable" }
        check(workDir.isDirectory || workDir.mkdirs()) { "Opera server check directory unavailable" }

        val invocationDir = File(workDir, "scan-${System.nanoTime()}").apply {
            check(mkdirs()) { "Opera server check directory unavailable" }
        }
        val process = try {
            ProcessBuilder(
                binary.absolutePath,
                "-list-proxies",
                "-country", region.name,
                "-estimate-proxy-speed",
                "-proxy-speed-timeout", "5s",
                "-proxy-speed-dl-limit", "16384",
                "-proxy-speed-test-url", "https://example.com/",
                "-timeout", "10s",
                "-init-retries", "1",
                "-verbosity", "60",
            ).directory(invocationDir).redirectErrorStream(true).start()
        } catch (e: Exception) {
            invocationDir.deleteRecursively()
            throw e
        }
        val rows = Collections.synchronizedList(mutableListOf<OperaProxyServer>())
        val reader = Thread({
            runCatching {
                process.inputStream.bufferedReader().use { input ->
                    var readingCsv = false
                    while (true) {
                        val line = input.readLine() ?: break
                        if (!readingCsv) {
                            readingCsv = line.startsWith(CSV_HEADER)
                            continue
                        }
                        parseServer(line)?.let(rows::add)
                    }
                }
            }
        }, "opera-server-catalog-reader").apply {
            isDaemon = true
            start()
        }

        try {
            if (!OperaProcessCompat.waitForExit(process, timeoutMs)) {
                OperaProcessCompat.forceStop(process)
                throw IOException("Opera server check timed out")
            }
            reader.join(1_000L)
            if (reader.isAlive) throw IOException("Opera server check output did not close")
            if (process.exitValue() != 0) throw IOException("Opera server check exited with ${process.exitValue()}")
        } finally {
            if (OperaProcessCompat.isAlive(process)) OperaProcessCompat.forceStop(process)
            reader.interrupt()
            invocationDir.deleteRecursively()
        }

        rows.distinctBy { it.selection }.sortedWith(
            compareBy<OperaProxyServer>({ it.latencyMs == null }, { it.latencyMs ?: Long.MAX_VALUE }, { it.host }),
        )
    }

    private fun parseServer(line: String): OperaProxyServer? {
        val fields = parseCsv(line) ?: return null
        if (fields.size < 5) return null
        val port = fields[4].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val ipAddress = fields[3].takeIf { address -> address.isNotBlank() && ADDRESS_HOST.matches(address) }
            ?: return null
        val latencyMs = fields.getOrNull(5)?.toLongOrNull()?.takeIf { it >= 0L }
        return OperaProxyServer(
            countryCode = fields[0],
            countryName = fields[1],
            host = fields[2],
            ipAddress = ipAddress,
            port = port,
            latencyMs = latencyMs,
        ).takeIf { OperaServerAddress.isValid(it.selection) }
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
        val ADDRESS_HOST = Regex("^[A-Za-z0-9.-]+$")
    }
}

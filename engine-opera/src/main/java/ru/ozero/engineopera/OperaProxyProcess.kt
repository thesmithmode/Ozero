package ru.ozero.engineopera

import java.io.File
import java.util.concurrent.TimeUnit
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.settings.OperaServerAddress

interface OperaProxyProcess {
    val alive: Boolean
    val exitCode: Int? get() = null
    fun stop()
}

fun interface OperaProxyLauncher {
    fun launch(config: OperaProxyConfig, port: Int): OperaProxyProcess
}

class SubprocessOperaProxyLauncher(
    private val binary: File,
    private val workDir: File,
    private val reportNativeOutput: (String) -> Unit = { line ->
        PersistentLoggers.warn("OperaNative", line)
    },
) : OperaProxyLauncher {
    override fun launch(config: OperaProxyConfig, port: Int): OperaProxyProcess {
        require(binary.isFile && binary.canExecute()) { "opera binary unavailable" }
        check(workDir.isDirectory || workDir.mkdirs()) { "opera working directory unavailable" }
        check(workDir.list()?.isEmpty() == true) { "opera working directory must be empty" }
        val serverFile = config.serverAddress?.let { address ->
            val (host, ip, serverPort) = requireNotNull(OperaServerAddress.parse(address))
            File.createTempFile("opera-endpoint-", ".csv", workDir.parentFile).apply {
                try {
                    writeText("country_code,host,ip_address,port\n${config.region.name},$host,$ip,$serverPort\n")
                } catch (error: Exception) {
                    delete()
                    throw error
                }
            }
        }
        val process = try {
            ProcessBuilder(OperaProxyCommand.build(binary, config, port, serverFile))
                .directory(workDir)
                .redirectErrorStream(true)
                .start()
        } catch (error: Exception) {
            serverFile?.delete()
            throw error
        }
        return try {
            process.outputStream.close()
            Thread {
                runCatching {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            OperaNativeDiagnostics.category(line)?.let { sanitized ->
                                runCatching { reportNativeOutput(sanitized) }
                            }
                        }
                    }
                }
            }.apply {
                isDaemon = true
                name = "opera-proxy-output"
                start()
            }
            object : OperaProxyProcess {
                override val alive: Boolean get() = process.isAlive
                override val exitCode: Int?
                    get() = if (process.isAlive) null else runCatching { process.exitValue() }.getOrNull()

                override fun stop() {
                    try {
                        process.destroy()
                        if (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
                            process.destroyForcibly()
                            check(process.waitFor(500, TimeUnit.MILLISECONDS)) { "opera process did not stop" }
                        }
                    } finally {
                        serverFile?.delete()
                    }
                }
            }
        } catch (e: Exception) {
            process.destroyForcibly()
            serverFile?.delete()
            throw e
        }
    }
}

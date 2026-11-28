package ru.ozero.engineopera

import java.io.File
import java.util.concurrent.TimeUnit
import ru.ozero.enginescore.PersistentLoggers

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
        val process = ProcessBuilder(OperaProxyCommand.build(binary, config, port))
            .directory(workDir)
            .redirectErrorStream(true)
            .start()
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
                    process.destroy()
                    if (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
                        process.destroyForcibly()
                        check(process.waitFor(500, TimeUnit.MILLISECONDS)) { "opera process did not stop" }
                    }
                }
            }
        } catch (e: Exception) {
            process.destroyForcibly()
            throw e
        }
    }
}

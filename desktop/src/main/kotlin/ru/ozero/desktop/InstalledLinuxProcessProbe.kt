package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

/** Owned client executables for the isolated installed Linux policy labs only. */
internal object InstalledLinuxProcessProbe {
    private const val PORT = 18080
    private val labDestinations = setOf(
        "203.0.113.14", "203.0.113.15", "203.0.113.16", "2001:db8::15", "2001:db8::16",
    )

    fun copyClient(target: Path): Path {
        val curl = Path.of("/usr/bin/curl").toRealPath()
        check(Files.isExecutable(curl)) { "Installed process-routing lab requires curl" }
        Files.createDirectories(target.parent)
        Files.copy(curl, target, StandardCopyOption.COPY_ATTRIBUTES)
        check(Files.isExecutable(target)) { "Process-routing lab client is not executable" }
        return target.toRealPath()
    }

    fun request(executable: Path, address: String): String? {
        require(address in labDestinations) { "Unexpected process-routing lab destination" }
        val host = if (':' in address) "[$address]" else address
        val process = ProcessBuilder(
            executable.toString(), "--disable", "--proxy", "", "--noproxy", "*", "--proto", "=http",
            "--http1.1", "--silent", "--show-error", "--fail",
            "--connect-timeout", "3", "--max-time", "5",
            "http://$host:$PORT/ozero-vpn-smoke",
        ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        return try {
            check(process.waitFor(8, TimeUnit.SECONDS)) { "Process-routing lab client timed out" }
            val body = process.inputStream.use { it.readNBytes(128).toString(Charsets.US_ASCII) }
            if (process.exitValue() == 0) {
                body
            } else {
                check(process.exitValue() in setOf(7, 28, 52, 55, 56) && body.isEmpty()) {
                    "Unexpected process-routing client failure: ${process.exitValue()}"
                }
                null
            }
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                check(process.waitFor(2, TimeUnit.SECONDS)) { "Process-routing lab client cleanup failed" }
            }
        }
    }
}

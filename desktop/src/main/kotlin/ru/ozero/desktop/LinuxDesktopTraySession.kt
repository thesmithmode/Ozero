package ru.ozero.desktop

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/** Uses the desktop session's XApp implementation without owning its status-icon monitor. */
internal class LinuxDesktopTraySession(
    process: Process,
    private val retire: () -> Unit = process.toHandle().let { handle ->
        {
            handle.destroy()
            if (handle.isAlive) handle.destroyForcibly()
        }
    },
) : AutoCloseable {
    private val closed = AtomicBoolean()
    private val reader = process.inputStream.bufferedReader(Charsets.UTF_8)
    private val writer = process.outputStream.bufferedWriter(Charsets.UTF_8)

    fun update(action: DesktopPowerAction, show: String, power: String, quit: String, status: String) {
        val encoder = Base64.getEncoder()
        val labels = listOf(show, power, quit, status).map { encoder.encodeToString(it.toByteArray(Charsets.UTF_8)) }
        val enabled = if (action.enabled) "1" else "0"
        val line = (listOf(action.name, enabled) + labels).joinToString("\t")
        require(line.length < MAX_UPDATE) { "Tray presentation is too large" }
        synchronized(writer) {
            if (closed.get()) return
            writer.write(line)
            writer.newLine()
            writer.flush()
        }
    }

    fun readEvent(): String? = reader.readLine()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Process.destroy() closes Java pipe streams synchronously and can wait on
        // an in-progress write. Signal only the exact child handle, not its streams.
        retire()
    }

    companion object {
        private const val MAX_UPDATE = 4096
        private val helper = Path.of("/usr/libexec/ozero/ozero-tray.py")

        fun start(): LinuxDesktopTraySession? {
            if (!System.getProperty("os.name").startsWith("Linux", ignoreCase = true) || !Files.isRegularFile(helper)) {
                return null
            }
            return try {
                LinuxDesktopTraySession(
                    ProcessBuilder("/usr/bin/python3", "-I", "-B", helper.toString())
                        .redirectError(ProcessBuilder.Redirect.INHERIT)
                        .start(),
                )
            } catch (_: IOException) {
                null
            }
        }
    }
}

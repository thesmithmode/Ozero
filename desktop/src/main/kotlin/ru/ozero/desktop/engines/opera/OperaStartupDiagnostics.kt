package ru.ozero.desktop.engines.opera

import java.util.EnumMap
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.settings.DesktopLogStore.Level

/** Only fixed event names, monotonic durations and child exit codes cross the native log boundary. */
internal class OperaStartupDiagnostics(
    private val record: (Level, String) -> Unit,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    enum class Event {
        AUTO_START,
        CSV_START,
        ALTERNATE_BOOTSTRAP,
        PROCESS_STARTED,
        REGISTER,
        DEVICE_REGISTER,
        DISCOVER,
        SELECT,
        LISTEN,
        SOCKS_READY,
        ENDPOINT_CONFIRMED,
        CANCELLED,
        CLEANED,
        PROCESS_EXIT,
        LAUNCH_FAILED,
        REGISTER_FAILED,
        DEVICE_REGISTER_FAILED,
        DISCOVER_SELECT_FAILED,
        SERVER_FAILED,
        LISTEN_FAILED,
        SOCKS_TIMEOUT,
        STARTUP_TIMEOUT,
        ENDPOINT_FAILED,
        CLEANUP_FAILED,
    }

    private val started = nanoTime()
    private val seen = EnumSet.noneOf(Event::class.java)
    private val failures = EnumMap<OperaBootstrapFailure.Stage, OperaBootstrapFailure.Observation>(
        OperaBootstrapFailure.Stage::class.java,
    )
    private var exitCode: Int? = null
    private var outputFinished = false
    private var failureReported = false

    // The raw go-socks5 logger also writes to this stream, even at ERROR verbosity.
    fun accept(line: String) {
        if (!line.startsWith("MAIN    : ")) return
        OperaBootstrapFailure.parse(line)?.let(::rememberFailure)
        val event = when (line.substringAfter(": INFO", "").trimStart()) {
            "Attempting action \"anonymous registration\", attempt #1..." -> Event.REGISTER
            "Attempting action \"device registration\", attempt #1..." -> Event.DEVICE_REGISTER
            "Attempting action \"discover\", attempt #1..." -> Event.DISCOVER
            "Action \"discover\" succeeded on attempt #1" -> Event.SELECT
            "Starting proxy server..." -> Event.LISTEN
            else -> if (line.contains(": CRITICAL Server terminated with a fatal error:")) {
                Event.SERVER_FAILED
            } else {
                return
            }
        }
        emit(event)
    }

    @Synchronized
    fun exited(code: Int) {
        exitCode = code
        val event = when (code) {
            9 -> Event.REGISTER_FAILED
            10 -> Event.DEVICE_REGISTER_FAILED
            12 -> Event.DISCOVER_SELECT_FAILED
            16 -> Event.LISTEN_FAILED
            else -> Event.PROCESS_EXIT
        }
        emit(event, code)
        reportFailureIfComplete()
    }

    @Synchronized
    fun finish() {
        outputFinished = true
        reportFailureIfComplete()
    }

    @Synchronized
    private fun rememberFailure(observation: OperaBootstrapFailure.Observation) {
        val previous = failures[observation.stage]
        if (previous?.terminal != true || observation.terminal) failures[observation.stage] = observation
    }

    private fun reportFailureIfComplete() {
        if (!outputFinished || failureReported) return
        val stage = when (exitCode) {
            9 -> OperaBootstrapFailure.Stage.REGISTER
            10 -> OperaBootstrapFailure.Stage.DEVICE_REGISTER
            12 -> OperaBootstrapFailure.Stage.DISCOVER
            else -> return
        }
        val failure = failures[stage] ?: return
        val category = failure.category ?: return
        failureReported = true
        runCatching { record(Level.WARN, "startup stage=${failure.stage} category=$category") }
    }

    @Synchronized
    fun emit(event: Event, exitCode: Int? = null) {
        if (!seen.add(event)) return
        runCatching {
            val elapsed = TimeUnit.NANOSECONDS.toMillis(nanoTime() - started)
            val exit = exitCode?.let { " exitCode=$it" }.orEmpty()
            val warning = event.name.endsWith("_FAILED") ||
                event.name.endsWith("_TIMEOUT") ||
                (exitCode != null && exitCode != 0)
            record(if (warning) Level.WARN else Level.INFO, "startup event=$event elapsedMs=$elapsed$exit")
        }
    }
}

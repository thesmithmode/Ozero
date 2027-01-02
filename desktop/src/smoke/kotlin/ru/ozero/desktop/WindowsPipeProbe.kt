package ru.ozero.desktop

import com.sun.jna.Function
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.PointerByReference
import ru.ozero.desktop.vpn.windows.WindowsSystemLibraries

/** Probe anonymous inheritable pipes in the already verified smoke process. */
internal object WindowsPipeProbe {
    enum class Point(val label: String) { EARLY("early"), LATE("late") }

    fun report(reportStage: (String) -> Unit) {
        runCatching { reportStage("package:${probeNative(true)}") }
    }

    internal fun reportAt(
        point: Point,
        reportStage: (String) -> Unit,
        probe: (Boolean) -> String = ::probeNative,
    ) {
        listOf(true, false).forEach { inherited ->
            val result = runCatching { probe(inherited) }.getOrDefault("pipe-probe-unavailable")
            val mode = if (inherited) "inherited" else "noninherited"
            runCatching { reportStage("package:pipe-${point.label}-$mode-$result") }
        }
    }

    internal fun reportPrivate(reportStage: (String) -> Unit, probe: () -> String = WindowsPrivatePipeProbe::probe) {
        val result = runCatching { probe() }.getOrDefault("pipe-probe-unavailable")
        runCatching { reportStage("package:pipe-private-$result") }
    }

    private fun probeNative(inherited: Boolean): String {
        val stage = runCatching {
            val kernel = WindowsSystemLibraries.kernel32
            val attributes = PipeSecurityAttributes().apply {
                inheritHandle = if (inherited) 1 else 0
                write()
            }
            val create = kernel.getFunction("CreatePipe", Function.ALT_CONVENTION)
            val close = kernel.getFunction("CloseHandle", Function.ALT_CONVENTION)
            probe(
                create = { read, write -> create.invokeInt(arrayOf(read, write, attributes.pointer, 0)) },
                lastError = Native::getLastError,
                close = { handle -> close.invokeInt(arrayOf(handle)) },
            )
        }.getOrDefault("pipe-probe-unavailable")
        return stage
    }

    internal fun probe(
        create: (PointerByReference, PointerByReference) -> Int,
        lastError: () -> Int,
        close: (Pointer) -> Int,
    ): String {
        val read = PointerByReference()
        val write = PointerByReference()
        val result = try {
            if (create(read, write) == 0) {
                if (lastError() == 5) "pipe-probe-access-denied" else "pipe-probe-other-error"
            } else if (read.value == null || write.value == null) {
                "pipe-probe-invalid-handles"
            } else {
                "pipe-probe-ok"
            }
        } catch (_: Throwable) {
            "pipe-probe-unavailable"
        }
        var closed = true
        listOfNotNull(read.value, write.value).forEach { handle ->
            if (runCatching { close(handle) }.getOrDefault(0) == 0) closed = false
        }
        return if (closed) result else "pipe-probe-close-failed"
    }

    @Structure.FieldOrder("length", "securityDescriptor", "inheritHandle")
    class PipeSecurityAttributes : Structure() {
        @JvmField
        var length: Int = size()

        @JvmField
        var securityDescriptor: Pointer? = null

        @JvmField
        var inheritHandle: Int = 1
    }
}

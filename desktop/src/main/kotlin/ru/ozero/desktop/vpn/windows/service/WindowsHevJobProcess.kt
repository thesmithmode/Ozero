package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.WString
import java.io.IOException
import java.nio.file.Path
import ru.ozero.desktop.vpn.windows.WindowsSystemLibraries

internal class WindowsHevJobProcess private constructor(
    private val kernel: NativeLibrary,
    private val job: Pointer,
    private val process: Pointer,
    private val thread: Pointer,
    private val outputRead: Pointer,
) : WindowsHevServiceProcess {
    private var closed = false
    private val outputTail = StringBuilder()
    private val outputReader = Thread(::captureOutput, "ozero-hev-service-output").apply {
        isDaemon = true
        start()
    }
    private fun k(name: String): Function = kernel.getFunction(name, Function.ALT_CONVENTION)

    override fun isAlive(): Boolean = exitCodeOrNull() == null

    override fun awaitExit(timeoutMillis: Long): Boolean {
        require(timeoutMillis >= 0L)
        val result = k("WaitForSingleObject").invokeInt(
            arrayOf(process, timeoutMillis.coerceAtMost(0xffff_fffeL).toInt()),
        )
        return when (result) {
            WAIT_OBJECT_0 -> true
            WAIT_TIMEOUT -> false
            else -> throw IOException("Could not wait for the service-owned HEV process")
        }
    }

    override fun exitCodeOrNull(): Int? {
        val exitCode = Memory(4)
        check(k("GetExitCodeProcess").invokeInt(arrayOf(process, exitCode)) != 0) {
            "Could not query the service-owned HEV process"
        }
        return exitCode.getInt(0).takeUnless { it == STILL_ACTIVE }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        if (isAlive()) {
            check(k("TerminateJobObject").invokeInt(arrayOf(job, STOP_EXIT_CODE)) != 0) {
                "Could not stop the service-owned HEV job"
            }
            check(awaitExit(STOP_TIMEOUT_MILLIS)) { "Service-owned HEV process did not stop" }
        }
        outputReader.join(500)
        if (outputReader.isAlive) {
            k("CloseHandle").invokeInt(arrayOf(outputRead))
            outputReader.join(500)
        }
        k("CloseHandle").invokeInt(arrayOf(thread))
        k("CloseHandle").invokeInt(arrayOf(process))
        k("CloseHandle").invokeInt(arrayOf(job))
        closed = true
    }

    override fun diagnosticTail(): String {
        if (!isAlive()) outputReader.join(500)
        return synchronized(outputTail) {
            outputTail.toString()
                .replace(Regex("(?i)(private[-_ ]?key\\s*[:=]\\s*)[^\\s,;]+"), "$1<redacted>")
                .replace(Regex("(?i)(password|token|secret)\\s*[:=]\\s*[^\\s,;]+"), "$1=<redacted>")
                .replace(Regex("[\\r\\n\\t]+"), " ")
                .filter { it == ' ' || it in '!'..'~' }
                .takeLast(MAX_DIAGNOSTIC_CHARS)
        }
    }

    private fun captureOutput() {
        val buffer = Memory(4096)
        val count = Memory(4)
        try {
            while (true) {
                count.clear()
                val ok = k("ReadFile").invokeInt(arrayOf(outputRead, buffer, 4096, count, Pointer.NULL))
                if (ok == 0) break
                val size = count.getInt(0)
                if (size <= 0) break
                val chunk = buffer.getByteArray(0, size).toString(Charsets.UTF_8)
                synchronized(outputTail) {
                    outputTail.append(chunk)
                    if (outputTail.length > MAX_DIAGNOSTIC_CHARS) {
                        outputTail.delete(0, outputTail.length - MAX_DIAGNOSTIC_CHARS)
                    }
                }
            }
        } finally {
            k("CloseHandle").invokeInt(arrayOf(outputRead))
        }
    }

    companion object {
        private const val JOB_OBJECT_EXTENDED_LIMIT_INFORMATION = 9
        private const val JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x2000
        private const val CREATE_SUSPENDED = 0x00000004
        private const val CREATE_NO_WINDOW = 0x08000000
        private const val WAIT_OBJECT_0 = 0
        private const val WAIT_TIMEOUT = 258
        private const val STILL_ACTIVE = 259
        private const val STOP_EXIT_CODE = 1
        private const val STOP_TIMEOUT_MILLIS = 5_000L
        private const val STARTF_USESTDHANDLES = 0x00000100
        private const val HANDLE_FLAG_INHERIT = 0x00000001
        private const val GENERIC_READ = 0x80000000.toInt()
        private const val GENERIC_WRITE = 0x40000000
        private const val OPEN_EXISTING = 3
        private const val MAX_DIAGNOSTIC_CHARS = 4_096

        fun start(executable: Path, config: Path, workingDirectory: Path): WindowsHevJobProcess {
            val kernel = WindowsSystemLibraries.kernel32
            val k: (String) -> Function = { kernel.getFunction(it, Function.ALT_CONVENTION) }
            var job: Pointer? = null
            var process: Pointer? = null
            var thread: Pointer? = null
            var outputRead: Pointer? = null
            var outputWrite: Pointer? = null
            var inputNull: Pointer? = null
            try {
                job = k("CreateJobObjectW").invokePointer(arrayOf(Pointer.NULL, Pointer.NULL))
                check(validHandle(job)) { "Could not create HEV child-process job" }
                val limits = Memory(if (Native.POINTER_SIZE == 8) 144 else 112)
                limits.clear()
                limits.setInt(16, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE)
                check(
                    k("SetInformationJobObject").invokeInt(
                        arrayOf(job, JOB_OBJECT_EXTENDED_LIMIT_INFORMATION, limits, limits.size().toInt()),
                    ) != 0,
                ) { "Could not configure HEV job cleanup policy" }

                val security = Memory(if (Native.POINTER_SIZE == 8) 24 else 12)
                security.clear()
                security.setInt(0, security.size().toInt())
                security.setInt(if (Native.POINTER_SIZE == 8) 16 else 8, 1)
                val readOut = Memory(Native.POINTER_SIZE.toLong())
                val writeOut = Memory(Native.POINTER_SIZE.toLong())
                check(k("CreatePipe").invokeInt(arrayOf(readOut, writeOut, security, 0)) != 0) {
                    "Could not create bounded HEV diagnostic pipe"
                }
                outputRead = readOut.getPointer(0)
                outputWrite = writeOut.getPointer(0)
                check(validHandle(outputRead) && validHandle(outputWrite)) {
                    "Windows returned invalid HEV diagnostic handles"
                }
                check(k("SetHandleInformation").invokeInt(arrayOf(outputRead, HANDLE_FLAG_INHERIT, 0)) != 0) {
                    "Could not protect HEV diagnostic read handle"
                }
                inputNull = k("CreateFileW").invokePointer(
                    arrayOf(WString("NUL"), GENERIC_READ, 3, security, OPEN_EXISTING, 0, Pointer.NULL),
                )
                check(validHandle(inputNull)) { "Could not create HEV input handle" }

                val startup = Memory(if (Native.POINTER_SIZE == 8) 104 else 68)
                startup.clear()
                startup.setInt(0, startup.size().toInt())
                val flagsOffset = if (Native.POINTER_SIZE == 8) 60 else 44
                val stdinOffset = if (Native.POINTER_SIZE == 8) 80 else 56
                startup.setInt(flagsOffset.toLong(), STARTF_USESTDHANDLES)
                startup.setPointer(stdinOffset.toLong(), inputNull)
                startup.setPointer((stdinOffset + Native.POINTER_SIZE).toLong(), outputWrite)
                startup.setPointer((stdinOffset + Native.POINTER_SIZE * 2).toLong(), outputWrite)
                val processInfo = Memory(Native.POINTER_SIZE * 2L + 8L)
                processInfo.clear()
                val commandLineSize =
                    (executable.toString().length + config.toString().length + 8L) * Native.WCHAR_SIZE
                val commandLine = Memory(commandLineSize)
                commandLine.setWideString(0, "\"$executable\" \"$config\"")
                val created = k("CreateProcessW").invokeInt(
                    arrayOf(
                        WString(executable.toString()), commandLine, Pointer.NULL, Pointer.NULL,
                        1, CREATE_SUSPENDED or CREATE_NO_WINDOW, Pointer.NULL,
                        WString(workingDirectory.toString()), startup, processInfo,
                    ),
                )
                check(created != 0) { "Could not create the service-owned HEV process" }
                process = processInfo.getPointer(0)
                thread = processInfo.getPointer(Native.POINTER_SIZE.toLong())
                check(validHandle(process) && validHandle(thread)) { "Windows returned an invalid HEV process handle" }
                k("CloseHandle").invokeInt(arrayOf(outputWrite))
                outputWrite = null
                k("CloseHandle").invokeInt(arrayOf(inputNull))
                inputNull = null
                check(k("AssignProcessToJobObject").invokeInt(arrayOf(job, process)) != 0) {
                    "Could not assign HEV to its service-owned cleanup job"
                }
                check(k("ResumeThread").invokeInt(arrayOf(thread)) != 0xffff_ffff.toInt()) {
                    "Could not start the service-owned HEV process"
                }
                return WindowsHevJobProcess(kernel, job, process, thread, outputRead).also { outputRead = null }
            } catch (failure: Throwable) {
                if (process != null && validHandle(process)) {
                    runCatching { k("TerminateProcess").invokeInt(arrayOf(process, STOP_EXIT_CODE)) }
                    runCatching { k("WaitForSingleObject").invokeInt(arrayOf(process, STOP_TIMEOUT_MILLIS.toInt())) }
                }
                if (job != null && validHandle(job)) {
                    runCatching { k("TerminateJobObject").invokeInt(arrayOf(job, STOP_EXIT_CODE)) }
                    runCatching { k("CloseHandle").invokeInt(arrayOf(job)) }
                }
                if (thread != null && validHandle(thread)) {
                    runCatching { k("CloseHandle").invokeInt(arrayOf(thread)) }
                }
                if (process != null && validHandle(process)) {
                    runCatching { k("CloseHandle").invokeInt(arrayOf(process)) }
                }
                listOfNotNull(outputRead, outputWrite, inputNull).filter(::validHandle).forEach {
                    runCatching { k("CloseHandle").invokeInt(arrayOf(it)) }
                }

                if (failure is IllegalArgumentException || failure is IOException) {
                    throw failure
                }
                throw IOException("Could not start HEV in an owned Windows job", failure)
            }
        }

        private fun validHandle(pointer: Pointer?): Boolean =
            pointer != null &&
                Pointer.nativeValue(pointer) != 0L &&
                Pointer.nativeValue(pointer) != -1L
    }
}

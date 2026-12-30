package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.WString
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.vpn.windows.WindowsSystemLibraries

internal interface WindowsHevJobNativeCalls {
    fun invokeInt(name: String, arguments: Array<out Any?>): Int
    fun invokePointer(name: String, arguments: Array<out Any?>): Pointer?
}

private class JnaWindowsHevJobNativeCalls(private val kernel: NativeLibrary) : WindowsHevJobNativeCalls {
    override fun invokeInt(name: String, arguments: Array<out Any?>): Int =
        kernel.getFunction(name, Function.ALT_CONVENTION).invokeInt(arguments)

    override fun invokePointer(name: String, arguments: Array<out Any?>): Pointer? =
        kernel.getFunction(name, Function.ALT_CONVENTION).invokePointer(arguments)
}

internal class WindowsHevJobProcess private constructor(
    private val nativeCalls: WindowsHevJobNativeCalls,
    private val job: Pointer,
    private val process: Pointer,
    private val thread: Pointer,
    private val outputRead: Pointer,
) : WindowsHevServiceProcess {
    private var closed = false
    private val outputReadClosed = AtomicBoolean(false)
    private val outputTail = StringBuilder()
    private val outputReader = Thread(::captureOutput, "ozero-hev-service-output").apply {
        isDaemon = true
        start()
    }
    override fun isAlive(): Boolean = exitCodeOrNull() == null

    override fun awaitExit(timeoutMillis: Long): Boolean {
        require(timeoutMillis >= 0L)
        val result = nativeCalls.invokeInt(
            "WaitForSingleObject",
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
        check(nativeCalls.invokeInt("GetExitCodeProcess", arrayOf(process, exitCode)) != 0) {
            "Could not query the service-owned HEV process"
        }
        return exitCode.getInt(0).takeUnless { it == STILL_ACTIVE }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        if (isAlive()) {
            check(nativeCalls.invokeInt("TerminateJobObject", arrayOf(job, STOP_EXIT_CODE)) != 0) {
                "Could not stop the service-owned HEV job"
            }
            check(awaitExit(STOP_TIMEOUT_MILLIS)) { "Service-owned HEV process did not stop" }
        }
        outputReader.join(500)
        if (outputReader.isAlive) {
            closeOutputRead()
            outputReader.join(500)
        }
        nativeCalls.invokeInt("CloseHandle", arrayOf(thread))
        nativeCalls.invokeInt("CloseHandle", arrayOf(process))
        nativeCalls.invokeInt("CloseHandle", arrayOf(job))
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
            while (!outputReadClosed.get()) {
                count.clear()
                val ok = nativeCalls.invokeInt("ReadFile", arrayOf(outputRead, buffer, 4096, count, Pointer.NULL))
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
            closeOutputRead()
        }
    }

    private fun closeOutputRead() {
        if (outputReadClosed.compareAndSet(false, true)) nativeCalls.invokeInt("CloseHandle", arrayOf(outputRead))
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
            return startWithNativeCalls(executable, config, workingDirectory, JnaWindowsHevJobNativeCalls(kernel))
        }

        internal fun startWithNativeCalls(
            executable: Path,
            config: Path,
            workingDirectory: Path,
            nativeCalls: WindowsHevJobNativeCalls,
        ): WindowsHevJobProcess {
            var job: Pointer? = null
            var process: Pointer? = null
            var thread: Pointer? = null
            var outputRead: Pointer? = null
            var outputWrite: Pointer? = null
            var inputNull: Pointer? = null
            try {
                job = nativeCalls.invokePointer("CreateJobObjectW", arrayOf(Pointer.NULL, Pointer.NULL))
                check(validHandle(job)) { "Could not create HEV child-process job" }
                val layout = WindowsProcessLayout(Native.POINTER_SIZE)
                configureJob(nativeCalls, job, layout)

                val security = Memory(layout.securitySize)
                security.clear()
                security.setInt(0, security.size().toInt())
                security.setInt(layout.inheritOffset, 1)
                val readOut = Memory(Native.POINTER_SIZE.toLong())
                val writeOut = Memory(Native.POINTER_SIZE.toLong())
                check(nativeCalls.invokeInt("CreatePipe", arrayOf(readOut, writeOut, security, 0)) != 0) {
                    "Could not create bounded HEV diagnostic pipe"
                }
                outputRead = readOut.getPointer(0)
                outputWrite = writeOut.getPointer(0)
                check(validHandle(outputRead) && validHandle(outputWrite)) {
                    "Windows returned invalid HEV diagnostic handles"
                }
                check(nativeCalls.invokeInt("SetHandleInformation", arrayOf(outputRead, HANDLE_FLAG_INHERIT, 0)) != 0) {
                    "Could not protect HEV diagnostic read handle"
                }
                inputNull = nativeCalls.invokePointer(
                    "CreateFileW",
                    arrayOf(WString("NUL"), GENERIC_READ, 3, security, OPEN_EXISTING, 0, Pointer.NULL),
                )
                check(validHandle(inputNull)) { "Could not create HEV input handle" }

                val processInfo = createSuspendedProcess(
                    nativeCalls, layout, executable, config, workingDirectory, inputNull, outputWrite,
                )
                process = processInfo.getPointer(0)
                thread = processInfo.getPointer(Native.POINTER_SIZE.toLong())
                check(validHandle(process) && validHandle(thread)) { "Windows returned an invalid HEV process handle" }
                val ownedJob = requireNotNull(job)
                val ownedProcess = requireNotNull(process)
                val ownedThread = requireNotNull(thread)
                val ownedOutputRead = requireNotNull(outputRead)
                nativeCalls.invokeInt("CloseHandle", arrayOf(outputWrite))
                outputWrite = null
                nativeCalls.invokeInt("CloseHandle", arrayOf(inputNull))
                inputNull = null
                check(nativeCalls.invokeInt("AssignProcessToJobObject", arrayOf(job, process)) != 0) {
                    "Could not assign HEV to its service-owned cleanup job"
                }
                check(nativeCalls.invokeInt("ResumeThread", arrayOf(thread)) != 0xffff_ffff.toInt()) {
                    "Could not start the service-owned HEV process"
                }
                return WindowsHevJobProcess(
                    nativeCalls,
                    ownedJob,
                    ownedProcess,
                    ownedThread,
                    ownedOutputRead,
                ).also { outputRead = null }
            } catch (failure: Throwable) {
                rollbackStartup(nativeCalls, job, process, thread, outputRead, outputWrite, inputNull)
                if (failure is IllegalArgumentException || failure is IOException) {
                    throw failure
                }
                throw IOException("Could not start HEV in an owned Windows job", failure)
            }
        }

        private fun rollbackStartup(
            nativeCalls: WindowsHevJobNativeCalls,
            job: Pointer?,
            process: Pointer?,
            thread: Pointer?,
            outputRead: Pointer?,
            outputWrite: Pointer?,
            inputNull: Pointer?,
        ) {
            if (process != null && validHandle(process)) {
                runCatching { nativeCalls.invokeInt("TerminateProcess", arrayOf(process, STOP_EXIT_CODE)) }
                runCatching {
                    nativeCalls.invokeInt("WaitForSingleObject", arrayOf(process, STOP_TIMEOUT_MILLIS.toInt()))
                }
            }
            if (job != null && validHandle(job)) {
                runCatching { nativeCalls.invokeInt("TerminateJobObject", arrayOf(job, STOP_EXIT_CODE)) }
                runCatching { nativeCalls.invokeInt("CloseHandle", arrayOf(job)) }
            }
            if (thread != null && validHandle(thread)) {
                runCatching { nativeCalls.invokeInt("CloseHandle", arrayOf(thread)) }
            }
            if (process != null && validHandle(process)) {
                runCatching { nativeCalls.invokeInt("CloseHandle", arrayOf(process)) }
            }
            listOfNotNull(outputRead, outputWrite, inputNull).filter(::validHandle).forEach {
                runCatching { nativeCalls.invokeInt("CloseHandle", arrayOf(it)) }
            }
        }

        private fun configureJob(nativeCalls: WindowsHevJobNativeCalls, job: Pointer?, layout: WindowsProcessLayout) {
            val limits = Memory(layout.jobLimitsSize)
            limits.clear()
            limits.setInt(16, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE)
            check(
                nativeCalls.invokeInt(
                    "SetInformationJobObject",
                    arrayOf(job, JOB_OBJECT_EXTENDED_LIMIT_INFORMATION, limits, limits.size().toInt()),
                ) != 0,
            ) { "Could not configure HEV job cleanup policy" }
        }

        private fun createSuspendedProcess(
            nativeCalls: WindowsHevJobNativeCalls,
            layout: WindowsProcessLayout,
            executable: Path,
            config: Path,
            workingDirectory: Path,
            inputNull: Pointer?,
            outputWrite: Pointer?,
        ): Memory {
            val startup = Memory(layout.startupSize)
            startup.clear()
            startup.setInt(0, startup.size().toInt())
            startup.setInt(layout.flagsOffset, STARTF_USESTDHANDLES)
            startup.setPointer(layout.stdinOffset, inputNull)
            startup.setPointer(layout.stdinOffset + Native.POINTER_SIZE, outputWrite)
            startup.setPointer(layout.stdinOffset + Native.POINTER_SIZE * 2, outputWrite)
            val processInfo = Memory(Native.POINTER_SIZE * 2L + 8L)
            processInfo.clear()
            val commandLineSize = (executable.toString().length + config.toString().length + 8L) * Native.WCHAR_SIZE
            val commandLine = Memory(commandLineSize)
            commandLine.setWideString(0, "\"$executable\" \"$config\"")
            val created = nativeCalls.invokeInt(
                "CreateProcessW",
                arrayOf(
                    WString(executable.toString()), commandLine, Pointer.NULL, Pointer.NULL,
                    1, CREATE_SUSPENDED or CREATE_NO_WINDOW, Pointer.NULL,
                    WString(workingDirectory.toString()), startup, processInfo,
                ),
            )
            check(created != 0) { "Could not create the service-owned HEV process" }
            return processInfo
        }

        private fun validHandle(pointer: Pointer?): Boolean =
            pointer != null &&
                Pointer.nativeValue(pointer) != 0L &&
                Pointer.nativeValue(pointer) != -1L
    }
}

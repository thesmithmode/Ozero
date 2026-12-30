package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.io.IOException
import java.nio.file.Path
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsHevJobProcessNativeMatrixTest {
    @Test
    fun `native startup binds suspended child to kill on close job before resuming`() {
        val native = FakeNative()
        val stages = mutableListOf<String>()
        val calls = object : WindowsHevJobNativeCalls by native {
            override fun invokeInt(name: String, arguments: Array<out Any?>): Int {
                when (name) {
                    "SetInformationJobObject" -> {
                        assertEquals(JOB_HANDLE.pointer, arguments[0])
                        assertEquals(9, arguments[1])
                        val limits = arguments[2] as Memory
                        assertEquals(0x2000, limits.getInt(16))
                        assertEquals(limits.size().toInt(), arguments[3])
                    }
                    "CreateProcessW" -> {
                        assertEquals(0x08000004, arguments[5])
                        val startup = arguments[8] as Memory
                        val stdin = startup.size() - 3L * Native.POINTER_SIZE
                        assertEquals(INPUT_HANDLE.pointer, startup.getPointer(stdin))
                        assertEquals(WRITE_HANDLE.pointer, startup.getPointer(stdin + Native.POINTER_SIZE))
                        assertEquals(WRITE_HANDLE.pointer, startup.getPointer(stdin + 2L * Native.POINTER_SIZE))
                    }
                    "AssignProcessToJobObject" -> {
                        assertEquals(JOB_HANDLE.pointer, arguments[0])
                        assertEquals(PROCESS_HANDLE.pointer, arguments[1])
                    }
                    "ResumeThread" -> assertEquals(THREAD_HANDLE.pointer, arguments[0])
                    else -> return native.invokeInt(name, arguments)
                }
                stages += name
                return native.invokeInt(name, arguments)
            }
        }
        start(calls).use {
            assertEquals(
                listOf("SetInformationJobObject", "CreateProcessW", "AssignProcessToJobObject", "ResumeThread"),
                stages,
            )
        }
    }

    @Test
    fun `active process diagnostics redact output before shutdown`() {
        val native = FakeNative(listOf("token=hidden ready".toByteArray())).apply { exitCode = STILL_ACTIVE }
        val captured = CountDownLatch(1)
        val calls = object : WindowsHevJobNativeCalls by native {
            override fun invokeInt(name: String, arguments: Array<out Any?>): Int {
                if (name == "ReadFile" && native.readCalls == 1) captured.countDown()
                return native.invokeInt(name, arguments)
            }
        }
        start(calls).use { process ->
            assertTrue(captured.await(2, TimeUnit.SECONDS))
            assertEquals("token=<redacted> ready", process.diagnosticTail())
            assertEquals(0, native.terminateJobCalls)
        }
    }

    @Test
    fun `zero and invalid job pointers never receive cleanup calls`() {
        for (invalid in listOf(0L, -1L)) {
            val native = FakeNative()
            val calls = object : WindowsHevJobNativeCalls by native {
                override fun invokePointer(name: String, arguments: Array<out Any?>): Pointer {
                    assertEquals("CreateJobObjectW", name)
                    return Pointer(invalid)
                }
            }
            assertThrows(IOException::class.java) { start(calls) }
            assertEquals(0, native.terminateJobCalls)
            assertEquals(0, native.closeCount(Handle(invalid)))
        }
    }

    @Test
    fun `invalid process information handles release only their valid peer`() {
        for (invalidProcess in listOf(true, false)) {
            val native = FakeNative()
            val calls = object : WindowsHevJobNativeCalls by native {
                override fun invokeInt(name: String, arguments: Array<out Any?>): Int {
                    val result = native.invokeInt(name, arguments)
                    if (name == "CreateProcessW") {
                        val offset = if (invalidProcess) 0L else Native.POINTER_SIZE.toLong()
                        (arguments.last() as Memory).setPointer(offset, Pointer(-1))
                    }
                    return result
                }
            }
            assertThrows(IOException::class.java) { start(calls) }
            assertEquals(0, native.closeCount(Handle(-1)))
            assertEquals(1, native.closeCount(if (invalidProcess) THREAD_HANDLE else PROCESS_HANDLE))
            assertEquals(if (invalidProcess) 0 else 1, native.terminateProcessCalls)
            assertEquals(1, native.closeCount(JOB_HANDLE))
        }
    }

    @Test
    fun `start captures output redacts secrets reports exit and closes every owned handle once`() {
        val native = FakeNative(
            outputChunks = listOf("private_key=abc token=xyz\nERROR\tline".toByteArray()),
        )
        val process = start(native)

        assertTrue(process.awaitExit(0xffff_ffffL))
        assertEquals(0xffff_fffe.toInt(), native.lastWaitTimeout)
        assertFalse(process.isAlive())
        assertEquals(0, process.exitCodeOrNull())
        assertEquals("private_key=<redacted> token=<redacted> ERROR line", process.diagnosticTail())

        process.close()
        process.close()

        assertEquals(1, native.closeCount(READ_HANDLE))
        assertEquals(1, native.closeCount(WRITE_HANDLE))
        assertEquals(1, native.closeCount(INPUT_HANDLE))
        assertEquals(1, native.closeCount(THREAD_HANDLE))
        assertEquals(1, native.closeCount(PROCESS_HANDLE))
        assertEquals(1, native.closeCount(JOB_HANDLE))
        assertEquals(0, native.terminateJobCalls)
    }

    @Test
    fun `wait timeout and unexpected wait status have distinct results`() {
        val native = FakeNative().apply { waitResult = WAIT_TIMEOUT }
        val process = start(native)

        assertFalse(process.awaitExit(5))
        native.waitResult = 7
        val failure = assertThrows(IOException::class.java) { process.awaitExit(5) }
        assertEquals("Could not wait for the service-owned HEV process", failure.message)

        native.exitCode = 0
        process.close()
    }

    @Test
    fun `exit query failure and active sentinel are distinguished`() {
        val native = FakeNative().apply { exitCode = STILL_ACTIVE }
        val process = start(native)
        assertTrue(process.isAlive())
        assertEquals(null, process.exitCodeOrNull())

        native.exitQueryResult = 0
        val failure = assertThrows(IllegalStateException::class.java) { process.exitCodeOrNull() }
        assertEquals("Could not query the service-owned HEV process", failure.message)

        native.exitCode = 0
        native.exitQueryResult = 1
        process.close()
    }

    @Test
    fun `close terminates live job waits then releases output reader and owned handles`() {
        val native = FakeNative(
            outputChunks = emptyList(),
            blockReadUntilOutputClosed = true,
        ).apply { exitCode = STILL_ACTIVE }
        val process = start(native)
        assertTrue(native.readerStarted.await(1, TimeUnit.SECONDS))

        process.close()

        assertEquals(1, native.terminateJobCalls)
        assertEquals(1, native.closeCount(JOB_HANDLE))
        assertEquals(1, native.closeCount(READ_HANDLE))
        process.close()
        assertEquals(1, native.closeCount(READ_HANDLE))
        assertEquals(1, native.closeCount(THREAD_HANDLE))
        assertEquals(1, native.closeCount(PROCESS_HANDLE))
    }

    @Test
    fun `failed termination or timed out shutdown retains a retryable process`() {
        val terminationFailure = FakeNative(outputChunks = emptyList()).apply {
            exitCode = STILL_ACTIVE
            terminateJobResult = 0
        }
        val process = start(terminationFailure)
        val failure = assertThrows(IllegalStateException::class.java) { process.close() }
        assertEquals("Could not stop the service-owned HEV job", failure.message)

        terminationFailure.terminateJobResult = 1
        terminationFailure.waitResult = WAIT_TIMEOUT
        val timeout = assertThrows(IllegalStateException::class.java) { process.close() }
        assertEquals("Service-owned HEV process did not stop", timeout.message)

        terminationFailure.waitResult = WAIT_OBJECT_0
        process.close()
        assertEquals(1, terminationFailure.closeCount(JOB_HANDLE))
    }

    @Test
    fun `startup failures unwind only handles already acquired`() {
        val jobFailure = FakeNative().apply { failAt = "SetInformationJobObject" }
        val jobException = assertThrows(IOException::class.java) { start(jobFailure) }
        assertEquals("Could not start HEV in an owned Windows job", jobException.message)
        assertEquals(1, jobFailure.closeCount(JOB_HANDLE))
        assertEquals(1, jobFailure.terminateJobCalls)
        assertEquals(0, jobFailure.closeCount(READ_HANDLE))

        val pipeFailure = FakeNative().apply { failAt = "CreatePipe" }
        assertThrows(IOException::class.java) { start(pipeFailure) }
        assertEquals(1, pipeFailure.closeCount(JOB_HANDLE))
        assertEquals(0, pipeFailure.closeCount(READ_HANDLE))

        val processFailure = FakeNative().apply { failAt = "CreateProcessW" }
        assertThrows(IOException::class.java) { start(processFailure) }
        assertEquals(1, processFailure.closeCount(JOB_HANDLE))
        assertEquals(1, processFailure.closeCount(READ_HANDLE))
        assertEquals(1, processFailure.closeCount(WRITE_HANDLE))
        assertEquals(1, processFailure.closeCount(INPUT_HANDLE))

        val assignmentFailure = FakeNative().apply { failAt = "AssignProcessToJobObject" }
        assertThrows(IOException::class.java) { start(assignmentFailure) }
        assertEquals(1, assignmentFailure.terminateProcessCalls)
        assertEquals(1, assignmentFailure.terminateJobCalls)
        assertEquals(1, assignmentFailure.closeCount(THREAD_HANDLE))
        assertEquals(1, assignmentFailure.closeCount(PROCESS_HANDLE))
        assertEquals(1, assignmentFailure.closeCount(JOB_HANDLE))
        assertEquals(1, assignmentFailure.closeCount(READ_HANDLE))

        val resumeFailure = FakeNative().apply { failAt = "ResumeThread" }
        assertThrows(IOException::class.java) { start(resumeFailure) }
        assertEquals(1, resumeFailure.terminateProcessCalls)
        assertEquals(1, resumeFailure.closeCount(THREAD_HANDLE))
        assertEquals(1, resumeFailure.closeCount(PROCESS_HANDLE))
    }

    @Test
    fun `startup rejects invalid native handles and releases only valid handles`() {
        val missingJob = FakeNative().apply { invalidPointerAt = "CreateJobObjectW" }
        assertThrows(IOException::class.java) { start(missingJob) }
        assertEquals(0, missingJob.closeCount(JOB_HANDLE))

        val badPipe = FakeNative().apply { invalidPipeHandle = "read" }
        assertThrows(IOException::class.java) { start(badPipe) }
        assertEquals(1, badPipe.closeCount(JOB_HANDLE))
        assertEquals(0, badPipe.closeCount(READ_HANDLE))
        assertEquals(1, badPipe.closeCount(WRITE_HANDLE))

        val badPipeWrite = FakeNative().apply { invalidPipeHandle = "write" }
        assertThrows(IOException::class.java) { start(badPipeWrite) }
        assertEquals(1, badPipeWrite.closeCount(JOB_HANDLE))
        assertEquals(1, badPipeWrite.closeCount(READ_HANDLE))
        assertEquals(0, badPipeWrite.closeCount(WRITE_HANDLE))

        val missingInput = FakeNative().apply { invalidPointerAt = "CreateFileW" }
        assertThrows(IOException::class.java) { start(missingInput) }
        assertEquals(1, missingInput.closeCount(JOB_HANDLE))
        assertEquals(1, missingInput.closeCount(READ_HANDLE))
        assertEquals(1, missingInput.closeCount(WRITE_HANDLE))

        val missingProcess = FakeNative().apply { invalidProcessHandle = true }
        assertThrows(IOException::class.java) { start(missingProcess) }
        assertEquals(1, missingProcess.closeCount(JOB_HANDLE))
        assertEquals(1, missingProcess.closeCount(THREAD_HANDLE))
        assertEquals(0, missingProcess.terminateProcessCalls)

        val missingThread = FakeNative().apply { invalidThreadHandle = true }
        assertThrows(IOException::class.java) { start(missingThread) }
        assertEquals(1, missingThread.closeCount(JOB_HANDLE))
        assertEquals(1, missingThread.closeCount(PROCESS_HANDLE))
        assertEquals(1, missingThread.terminateProcessCalls)
    }

    @Test
    fun `output capture stops on an empty successful read and diagnostic tail is bounded`() {
        val native = FakeNative(
            outputChunks = listOf(ByteArray(0), "not read".toByteArray()),
        )
        val process = start(native)
        native.exitCode = 0

        assertEquals("", process.diagnosticTail())
        assertEquals(1, native.readCalls)
        process.close()

        val longNative = FakeNative(outputChunks = listOf("x".repeat(4096).toByteArray(), "yz".toByteArray()))
        val longProcess = start(longNative)
        longNative.exitCode = 0
        assertEquals(4096, longProcess.diagnosticTail().length)
        longProcess.close()
    }

    @Test
    fun `startup preserves typed exceptions and continues rollback after every native cleanup throws`() {
        listOf(IOException("assignment"), IllegalArgumentException("assignment"), IllegalStateException("assignment"))
            .forEach { cause ->
                val native = FakeNative()
                val rollback = mutableListOf<String>()
                val calls = object : WindowsHevJobNativeCalls by native {
                    var failed = false

                    override fun invokeInt(name: String, arguments: Array<out Any?>): Int {
                        if (name == "AssignProcessToJobObject") {
                            failed = true
                            throw cause
                        }
                        if (!failed) return native.invokeInt(name, arguments)
                        rollback += if (name == "CloseHandle") {
                            "close " + Pointer.nativeValue(arguments.first() as Pointer)
                        } else {
                            name
                        }
                        throw IOException("rollback")
                    }
                }

                val thrown = assertThrows(Exception::class.java) { start(calls) }
                if (cause is IllegalStateException) {
                    assertTrue(thrown is IOException)
                    assertSame(cause, thrown.cause)
                } else {
                    assertSame(cause, thrown)
                }
                assertEquals(1, native.closeCount(INPUT_HANDLE))
                assertEquals(1, native.closeCount(WRITE_HANDLE))
                assertEquals(
                    listOf("TerminateProcess", "WaitForSingleObject", "TerminateJobObject") +
                        listOf(JOB_HANDLE, THREAD_HANDLE, PROCESS_HANDLE, READ_HANDLE).map { "close " + it.value },
                    rollback,
                )
            }
    }

    @Test
    fun `failed pipe inheritance setup releases both pipe ends before any input or process allocation`() {
        val native = FakeNative().apply { failAt = "SetHandleInformation" }

        val failure = assertThrows(IOException::class.java) { start(native) }

        assertEquals("Could not protect HEV diagnostic read handle", failure.cause?.message)
        assertEquals(1, native.terminateJobCalls)
        assertEquals(0, native.terminateProcessCalls)
        listOf(READ_HANDLE, WRITE_HANDLE, JOB_HANDLE).forEach { assertEquals(1, native.closeCount(it)) }
        listOf(INPUT_HANDLE, THREAD_HANDLE, PROCESS_HANDLE).forEach { assertEquals(0, native.closeCount(it)) }
    }

    @Test
    fun `diagnostic filtering handles split field names control characters and printable boundaries`() {
        val chunks = listOf("Private K", "ey: value,Pass", "word=abc;SECRET:xyz", "\r\n\t\u001f !~\u007fΩ")
        val process = start(FakeNative(chunks.map { it.toByteArray() }))

        process.use {
            assertEquals("Private Key: <redacted>,Password=<redacted>;SECRET=<redacted>  !~", it.diagnosticTail())
        }
    }

    @Test
    fun `negative waits never reach native code and large finite timeouts avoid the infinite sentinel`() {
        val native = FakeNative()
        start(native).use { process ->
            assertThrows(IllegalArgumentException::class.java) { process.awaitExit(-1) }
            assertEquals(null, native.lastWaitTimeout)
            listOf(0L, Int.MAX_VALUE.toLong(), 0x8000_0000L, 0xffff_fffeL, Long.MAX_VALUE).forEach { timeout ->
                assertTrue(process.awaitExit(timeout))
                assertEquals(if (timeout == Long.MAX_VALUE) -2 else timeout.toInt(), native.lastWaitTimeout)
            }
        }
    }

    private fun start(native: WindowsHevJobNativeCalls) = WindowsHevJobProcess.startWithNativeCalls(
        executable = Path.of("C:/Ozero/hev.exe"),
        config = Path.of("C:/ProgramData/Ozero/hev.yaml"),
        workingDirectory = Path.of("C:/ProgramData/Ozero"),
        nativeCalls = native,
    )

    private class FakeNative(
        outputChunks: List<ByteArray> = emptyList(),
        private val blockReadUntilOutputClosed: Boolean = false,
    ) : WindowsHevJobNativeCalls {
        private val chunks = ArrayDeque(outputChunks)
        private val closedHandles = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val readerStarted = CountDownLatch(1)
        private val releaseRead = CountDownLatch(1)
        var failAt: String? = null
        var invalidPointerAt: String? = null
        var invalidPipeHandle: String? = null
        var invalidProcessHandle: Boolean = false
        var invalidThreadHandle: Boolean = false
        var exitCode: Int = 0
        var exitQueryResult: Int = 1
        var waitResult: Int = WAIT_OBJECT_0
        var terminateJobResult: Int = 1
        var lastWaitTimeout: Int? = null
        var terminateJobCalls: Int = 0
        var terminateProcessCalls: Int = 0
        var readCalls: Int = 0

        override fun invokePointer(name: String, arguments: Array<out Any?>): Pointer? = when (name) {
            "CreateJobObjectW" -> if (invalidPointerAt == name) Pointer.NULL else JOB_HANDLE.pointer
            "CreateFileW" -> if (invalidPointerAt == name) Pointer.NULL else INPUT_HANDLE.pointer
            else -> error("Unexpected pointer call $name")
        }

        override fun invokeInt(name: String, arguments: Array<out Any?>): Int = when (name) {
            "SetInformationJobObject", "SetHandleInformation", "AssignProcessToJobObject" -> {
                if (failAt == name) 0 else 1
            }
            "CreatePipe" -> createPipe(name, arguments)
            "CreateProcessW" -> createProcess(name, arguments)
            "ResumeThread" -> if (failAt == name) -1 else 1
            "TerminateJobObject", "TerminateProcess" -> terminate(name)
            "WaitForSingleObject" -> {
                lastWaitTimeout = arguments[1] as Int
                waitResult
            }
            "GetExitCodeProcess" -> {
                (arguments[1] as Memory).setInt(0, exitCode)
                exitQueryResult
            }
            "ReadFile" -> readFile(arguments)
            "CloseHandle" -> closeHandle(arguments)
            else -> error("Unexpected function call $name")
        }

        private fun terminate(name: String): Int {
            if (name == "TerminateJobObject") {
                terminateJobCalls++
                if (terminateJobResult != 0) exitCode = 0
                return terminateJobResult
            }
            terminateProcessCalls++
            exitCode = 0
            return 1
        }

        private fun closeHandle(arguments: Array<out Any?>): Int {
            val handle = Pointer.nativeValue(arguments[0] as Pointer)
            closedHandles += handle
            if (blockReadUntilOutputClosed && handle == READ_HANDLE.value) releaseRead.countDown()
            return 1
        }

        private fun createPipe(name: String, arguments: Array<out Any?>): Int {
            return if (failAt == name) {
                0
            } else {
                (arguments[0] as Memory).setPointer(
                    0,
                    if (invalidPipeHandle == "read") Pointer.NULL else READ_HANDLE.pointer,
                )
                (arguments[1] as Memory).setPointer(
                    0,
                    if (invalidPipeHandle == "write") Pointer.NULL else WRITE_HANDLE.pointer,
                )
                1
            }
        }

        private fun createProcess(name: String, arguments: Array<out Any?>): Int {
            return if (failAt == name) {
                0
            } else {
                val info = arguments[9] as Memory
                info.setPointer(0, if (invalidProcessHandle) Pointer.NULL else PROCESS_HANDLE.pointer)
                info.setPointer(
                    Native.POINTER_SIZE.toLong(),
                    if (invalidThreadHandle) Pointer.NULL else THREAD_HANDLE.pointer,
                )
                1
            }
        }

        fun closeCount(handle: Handle) = closedHandles.count { it == handle.value }

        private fun readFile(arguments: Array<out Any?>): Int {
            readCalls++
            readerStarted.countDown()
            if (blockReadUntilOutputClosed) {
                releaseRead.await(2, TimeUnit.SECONDS)
                return 0
            }
            if (chunks.isEmpty()) return 0
            val chunk = chunks.removeFirst()
            val buffer = arguments[1] as Memory
            val size = minOf(chunk.size, arguments[2] as Int)
            if (size > 0) buffer.write(0, chunk, 0, size)
            (arguments[3] as Memory).setInt(0, size)
            return 1
        }
    }

    private data class Handle(val value: Long) {
        val pointer: Pointer get() = Pointer.createConstant(value)
    }

    private companion object {
        const val WAIT_OBJECT_0 = 0
        const val WAIT_TIMEOUT = 258
        const val STILL_ACTIVE = 259
        val JOB_HANDLE = Handle(0x100)
        val PROCESS_HANDLE = Handle(0x101)
        val THREAD_HANDLE = Handle(0x102)
        val READ_HANDLE = Handle(0x103)
        val WRITE_HANDLE = Handle(0x104)
        val INPUT_HANDLE = Handle(0x105)
    }
}

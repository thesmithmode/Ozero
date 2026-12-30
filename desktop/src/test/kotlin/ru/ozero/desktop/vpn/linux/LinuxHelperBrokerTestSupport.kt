package ru.ozero.desktop.vpn.linux

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

internal fun newClient(process: FakeBrokerProcess) = LinuxHelperSessionBrokerClient(
    launchBroker = { process },
    expectedUid = { 1000L },
    startupTimeoutMillis = 2_000,
    defaultRequestTimeoutMillis = 2_000,
)

internal fun uuid(): String = UUID.randomUUID().toString()

internal class ClosedBeforeReadyProcess(private val exitCode: Int) : Process() {
    override fun getOutputStream() = java.io.ByteArrayOutputStream()
    override fun getInputStream() = ByteArrayInputStream(ByteArray(0))
    override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))
    override fun waitFor(): Int = exitCode
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
    override fun exitValue(): Int = exitCode
    override fun destroy() = Unit
    override fun destroyForcibly(): Process = this
}

internal class PendingReadinessProcess : Process() {
    private val exited = CountDownLatch(1)
    private val clientInput = object : InputStream() {
        override fun read(): Int {
            try {
                exited.await()
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Fake helper input was interrupted", interrupted)
            }
            return -1
        }
    }
    val destroyCalls = AtomicInteger()
    val requestBytes = java.io.ByteArrayOutputStream()
    private var resultCode = 0

    override fun getOutputStream() = requestBytes
    override fun getInputStream() = clientInput
    override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))
    override fun waitFor(): Int {
        exited.await()
        return resultCode
    }

    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = exited.await(timeout, unit)
    override fun exitValue(): Int = if (exited.count == 0L) resultCode else throw IllegalThreadStateException()

    override fun destroy() {
        destroyCalls.incrementAndGet()
        resultCode = 0
        exited.countDown()
    }

    override fun destroyForcibly(): Process = apply { destroy() }
}

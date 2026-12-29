package ru.ozero.desktop.engines.fptn

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import ru.ozero.desktop.vpn.routing.RoutePlan

internal class FptnLifecycleRunnerFixture(
    failRouteCloseCount: Int = 0,
    failTunCloseCount: Int = 0,
    includeEgressTarget: Boolean = false,
    exitDuringControlWrite: Boolean = false,
) {
    @Volatile var linkPresent = true
    val process = FptnLifecycleFakeProcess()
    val controlBytes = ByteArrayOutputStream()
    val workspace: Path = Files.createTempDirectory("ozero-fptn-lifecycle-test")
    val routeCloseCount = AtomicInteger()
    val tunCloseCount = AtomicInteger()
    val session = FptnRunnerSession(
        process = process,
        eventReader = BufferedReader(StringReader("")),
        controlInput = if (exitDuringControlWrite) {
            object : OutputStream() {
                override fun write(value: Int) {
                    process.exit(0)
                    throw IOException("Child closed stdin")
                }
            }
        } else {
            controlBytes
        },
        routeLease = AutoCloseable {
            if (routeCloseCount.incrementAndGet() <= failRouteCloseCount) error("synthetic route cleanup failure")
        },
        tunLease = AutoCloseable {
            if (tunCloseCount.incrementAndGet() <= failTunCloseCount) error("synthetic TUN cleanup failure")
        },
        workspace = workspace,
        egressTarget = if (includeEgressTarget) {
            DesktopFptnEgressTarget.create(
                plan = RoutePlan(
                    interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
                    addresses = listOf("10.7.0.2/32"),
                    mtu = 1420,
                    fwmark = null,
                    tunnelRoutes = listOf("0.0.0.0/1"),
                    bypassRoutes = listOf("198.51.100.1/32"),
                    bypassLan = false,
                    externalTunnel = false,
                    dnsServers = listOf("1.1.1.1", "8.8.8.8"),
                ),
                processAlive = process::isAlive,
                exit = process.onExit().thenApply { it.exitValue() },
                interfaceExists = { linkPresent },
                parentHelperLeaseId = null,
                isWindows = true,
            )
        } else {
            null
        },
    )
}

internal class FptnLifecycleFakeProcess : Process() {
    @Volatile private var alive = true
    private val completion = CompletableFuture<Process>()
    private val stdin = ByteArrayInputStream(ByteArray(0))
    private val stdout = ByteArrayOutputStream()
    private val stderr = ByteArrayInputStream(ByteArray(0))
    private var code = 0

    override fun getOutputStream(): OutputStream = stdout
    override fun getInputStream(): InputStream = stdin
    override fun getErrorStream(): InputStream = stderr
    override fun waitFor(): Int {
        alive = false
        completion.complete(this)
        return code
    }
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
        alive = false
        completion.complete(this)
        return true
    }
    override fun exitValue(): Int {
        check(!alive) { "process is still running" }
        return code
    }
    override fun destroy() {
        alive = false
        completion.complete(this)
    }
    override fun destroyForcibly(): Process {
        destroy()
        return this
    }
    override fun isAlive(): Boolean = alive
    var onObservation: () -> Unit = {}
    override fun onExit(): CompletableFuture<Process> = completion.also { onObservation() }

    fun exit(exitCode: Int) {
        code = exitCode
        alive = false
        completion.complete(this)
    }
}

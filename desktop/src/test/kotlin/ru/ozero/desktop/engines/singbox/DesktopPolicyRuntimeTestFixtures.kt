package ru.ozero.desktop.engines.singbox

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject

internal fun desktopPolicyRuntimeFakeRunner(
    directory: Path,
    events: MutableList<String>,
    runtimeOwner: AutoCloseable? = null,
) = SingboxPolicyTunRunner(
    process = DesktopPolicyRuntimeFakeProcess(events),
    deviceFactory = PolicyTunDeviceLeaseFactory {
        events += "device:create"
        AutoCloseable { events += "device:close" }
    },
    routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
        events += "routes:activate"
        AutoCloseable { events += "routes:close" }
    },
    privateDataDirectory = directory,
    interfaceProbe = PolicyTunInterfaceProbe { true },
    pollIntervalMillis = 1,
    runtimeOwner = runtimeOwner,
)

internal class DesktopPolicyRuntimeFakeProcess(private val events: MutableList<String>) : PolicyTunProcess {
    @Volatile private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped

    override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State {
        events += "process:start"
        return PolicyTunProcess.State.Running(77).also { current = it }
    }

    override fun state(): PolicyTunProcess.State = current
    override fun exitSignal(): CompletableFuture<Int>? = null

    override fun stop(): PolicyTunProcess.State {
        events += "process:stop"
        current = PolicyTunProcess.State.Stopped
        return current
    }
}

internal class DesktopPolicyRuntimeTestTarget(
    override val engineId: String,
    override val port: Int,
    private val events: MutableList<String>,
    private val failFirstClose: Boolean = false,
) : PolicyTunTarget {
    val closeCount = AtomicInteger()
    override val upstreamHosts: List<String> = listOf("${engineId.lowercase()}.example")
    override val isBridge: Boolean = false
    override val interfaceName: String? = null
    override val host: String = "127.0.0.1"
    override val parentHelperLeaseId: String? = null
    override val startsAfterProtectedRoutes: Boolean = false
    override fun startAfterProtectedRoutes(bypassRoutes: Collection<String>) = Unit
    override fun exitSignal(): CompletionStage<*>? = null
    override fun isExited(): Boolean = false
    override fun outboundJson(): JSONObject = JSONObject()
        .put("type", "socks")
        .put("tag", "engine")
        .put("server", host)
        .put("server_port", port)

    override fun close() {
        val attempt = closeCount.incrementAndGet()
        events += "target:$engineId"
        if (failFirstClose && attempt == 1) error("Target cleanup failed")
    }
}

internal fun deleteDesktopPolicyRuntimeTree(path: Path) {
    if (!Files.exists(path)) return
    Files.walk(path).use { entries ->
        entries.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }
}

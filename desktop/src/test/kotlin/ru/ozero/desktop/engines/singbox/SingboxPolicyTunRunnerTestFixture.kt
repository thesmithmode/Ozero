package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import org.json.JSONObject
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

internal abstract class SingboxPolicyTunRunnerTestFixture {
    protected fun runner(process: PolicyTunProcess, events: MutableList<String>) = SingboxPolicyTunRunner(
        process = process,
        deviceFactory = PolicyTunDeviceLeaseFactory {
            events += "device.start"
            AutoCloseable { events += "device.stop" }
        },
        routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
            events += "routes.start"
            AutoCloseable { events += "routes.stop" }
        },
        privateDataDirectory = Path.of("/private"),
        interfaceProbe = PolicyTunInterfaceProbe { true },
    )

    protected fun target(events: MutableList<String> = mutableListOf()): PolicyTunTargetProxy =
        PolicyTunTargetProxy.start(
            engine = object : DesktopProxyEngine, AutoCloseable {
                override val id: String = "OPERA"
                override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", 24000) {
                    events += "target.stop"
                }
                override fun close() {
                    events += "engine.close"
                }
            },
            configJson = "{}",
            upstreamHosts = listOf("proxy.example"),
        )

    protected fun targetWithCloseAction(
        events: MutableList<String>,
        engineId: String,
        port: Int,
        closeAction: () -> Unit,
    ): PolicyTunTargetProxy = PolicyTunTargetProxy.start(
        engine = object : DesktopProxyEngine, AutoCloseable {
            override val id: String = engineId
            override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", port, closeAction = {
                events += "$engineId.session.close"
                closeAction()
            })
            override fun close() {
                events += "$engineId.engine.close"
            }
        },
        configJson = "{}",
        upstreamHosts = listOf("$engineId.example"),
    )

    protected fun validConfig(port: Int): String =
        targetWithCloseAction(mutableListOf(), "OPERA", port) {}.use { target ->
            val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
            JSONObject(SingboxPolicyTunConfig.build(policy, target)).toString(2)
        }

    protected class FakeProcess(
        private val events: MutableList<String>,
        private val startState: PolicyTunProcess.State = PolicyTunProcess.State.Running(12),
    ) : PolicyTunProcess {
        val exit = CompletableFuture<Int>()
        private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped

        override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State {
            events += "process.start"
            current = startState
            return current
        }

        override fun state(): PolicyTunProcess.State =
            if (exit.isDone && current != PolicyTunProcess.State.Stopped) {
                PolicyTunProcess.State.Failed("exited")
            } else {
                current
            }

        override fun exitSignal() = exit.minimalCompletionStage()

        override fun stop(): PolicyTunProcess.State {
            events += "process.stop"
            current = PolicyTunProcess.State.Stopped
            exit.cancel(false)
            return current
        }
    }
}

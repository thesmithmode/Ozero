package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession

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

    protected fun validConfig(port: Int) =
        """
        {
          "log": {"level": "warn"},
          "inbounds": [{"type": "tun", "interface_name": "ozero-sbox", "address": ["10.89.0.1/30"], "mtu": 1280, "auto_route": false, "strict_route": true}],
          "outbounds": [
            {"type": "socks", "tag": "engine", "server": "127.0.0.1", "server_port": $port},
            {"type": "direct", "tag": "direct"},
            {"type": "block", "tag": "block"}
          ],
          "dns": {
            "strategy": "ipv4_only",
            "servers": [
              {"type": "fakeip", "tag": "ozero-fakeip"},
              {"type": "udp", "tag": "ozero-engine-dns", "server": "1.1.1.1", "server_port": 53, "detour": "engine"}
            ],
            "rules": [
              {"query_type": ["AAAA"], "action": "predefined", "rcode": "NOERROR"},
              {"action": "route", "server": "ozero-fakeip"}
            ],
            "final": "ozero-engine-dns"
          },
          "route": {"find_process": true, "auto_detect_interface": true, "final": "engine", "rules": []}
        }
        """.trimIndent()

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
            if (exit.isDone) PolicyTunProcess.State.Failed("exited") else current

        override fun exitSignal() = exit.minimalCompletionStage()

        override fun stop(): PolicyTunProcess.State {
            events += "process.stop"
            current = PolicyTunProcess.State.Stopped
            exit.cancel(false)
            return current
        }
    }
}

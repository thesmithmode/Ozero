package ru.ozero.desktop

import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.RunDependencies
import ru.ozero.desktop.engines.masque.DesktopMasqueAdapter
import ru.ozero.desktop.engines.masque.DesktopMasqueRuntime
import ru.ozero.desktop.engines.opera.OperaDesktopEngine
import ru.ozero.desktop.engines.opera.OperaDesktopRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.settings.DesktopExecutableWorkspace
import ru.ozero.desktop.vpn.core.DesktopLoopbackOnlyProxyEngine
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopProxyEngineFactory
import ru.ozero.desktop.vpn.core.DesktopProxyEngineFactoryImplementation
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.RoutePlan

/** Installed binaries against private fixtures; never used by normal app startup. */
internal object InstalledLinuxNativeProxyPolicySmoke {
    private const val PEER = "192.0.2.2"
    private const val DESTINATION = "203.0.113.14"
    private val fixture = Path.of("/run/ozero-policy-lab/native-proxy")

    fun exerciseOpera(dependencies: RunDependencies) {
        val port = Files.readString(fixture.resolve("port")).trim().toInt()
        check(port in 1..65535)
        val system = OperaDesktopRuntime.system()
        val runtime = OperaDesktopRuntime(
            launch = { command, workDir ->
                system.launch(
                    command + listOf(
                        "-api-address", PEER,
                        "-api-login", "local-smoke",
                        "-api-password", "local-fixture-password",
                        "-override-proxy-address", "$PEER:$port",
                        "-cafile", fixture.resolve("ca.pem").toString(),
                    ),
                    workDir,
                )
            },
            reserveEphemeralPort = system.reserveEphemeralPort,
            isSocks5Ready = system.isSocks5Ready,
            nanoTime = system.nanoTime,
            sleep = system.sleep,
            stopProcess = system.stopProcess,
            isWindows = system.isWindows,
            isSupportedPlatform = system.isSupportedPlatform,
            isPortTaken = system.isPortTaken,
            record = system.record,
        )
        val factory = factory { binary, workspace -> OperaDesktopEngine(binary, workspace, 45_000, runtime) }
        val config = JSONObject().put("region", "EU").put("selection", "FIRST")
            .put("serverAddress", "eu0.sec-tunnel.com,$PEER:$port").toString()
        runPolicy(dependencies, factory, DesktopProxyEngineFactory.OPERA_ID, "opera", config, "OPERA")
    }

    fun exerciseMasque(dependencies: RunDependencies) {
        val port = Files.readString(fixture.resolve("port")).trim().toInt()
        check(port in 1..65535)
        val transport = Files.readString(fixture.resolve("transport")).trim()
        check(transport in setOf("H2", "H3"))
        val system = DesktopMasqueRuntime.system(::socksReady)
        val runtime = DesktopMasqueRuntime(
            launch = { command, workspace, ready ->
                system.launch(command + listOf("--connect-port", port.toString()), workspace, ready)
            },
            allocateLoopbackPort = system.allocateLoopbackPort,
            nanoTime = system.nanoTime,
            sleep = system.sleep,
            readinessProbe = system.readinessProbe,
            readyHookAvailable = system.readyHookAvailable,
        )
        val factory = factory { binary, workspace -> DesktopMasqueAdapter(binary, workspace, runtime) }
        val profile = JSONObject(Files.readString(fixture.resolve("valid.json")))
            .put("access_token", "local-fixture")
        val config = JSONObject().put("profileJson", profile.toString()).put("transport", transport)
            .put("ipv6Enabled", false).toString()
        runPolicy(dependencies, factory, DesktopProxyEngineFactory.MASQUE_ID, "masque", config, "MASQUE_$transport")
    }

    private fun socksReady(port: Int): Boolean = try {
        Socket().use { socket ->
            socket.soTimeout = 500
            socket.connect(InetSocketAddress("127.0.0.1", port), 300)
            socket.getOutputStream().write(byteArrayOf(5, 1, 0))
            socket.getInputStream().readNBytes(2).contentEquals(byteArrayOf(5, 0))
        }
    } catch (_: java.io.IOException) {
        false
    }

    private fun factory(
        createAdapter: (Path, Path) -> DesktopLoopbackOnlyProxyEngine,
    ) = DesktopProxyEngineFactoryImplementation(
        resourceOpener = { InstalledLinuxNativeProxyPolicySmoke::class.java.getResourceAsStream(it) },
        createWorkspace = { DesktopExecutableWorkspace.create("ozero-desktop-proxy-") },
        setPermissions = { path, permissions -> Files.setPosixFilePermissions(path, permissions) },
        deleteTree = { root ->
            if (Files.exists(root)) {
                Files.walk(root).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
                }
            }
        },
        createAdapter = { _, binary, workspace -> createAdapter(binary, workspace) },
        registerMasque = { _, _, _ -> error("MASQUE registration is not part of this fixture") },
        listOperaServers = { _, _, _ -> error("Opera discovery is not part of this fixture") },
    )

    private fun runPolicy(
        dependencies: RunDependencies,
        factory: DesktopProxyEngineFactoryImplementation,
        engineId: String,
        routingId: String,
        config: String,
        label: String,
    ) {
        val store = InstalledLinuxPolicyTunSmoke.createLabPolicyStore(fixture.resolve("policy.json"))
        DesktopPolicyRuntime(store).use { controller ->
            val outcome = controller.connectWithOutcome(
                factory.create(engineId), config, listOf(PEER),
                bypassLan = false, routingEngineId = routingId, ipv6Enabled = false,
            ).get(100, TimeUnit.SECONDS)
            check(outcome == DesktopProxyConnection.StartOutcome.Started) { "$label policy TUN failed: $outcome" }
            try {
                InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, PEER, "lab0")
                InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, DESTINATION, RoutePlan.SINGBOX_LINUX_INTERFACE)
                awaitInstalledHttpsProbe("OZERO_INSTALLED_POLICY_NATIVE_HTTPS", "native-https-control", label)
            } finally {
                check(controller.disconnect().get(60, TimeUnit.SECONDS)) { "$label policy cleanup failed" }
            }
            check(controller.snapshot().state == DesktopVpnController.State.STOPPED)
        }
        InstalledLinuxPolicyTunSmoke.requireLabNetwork(dependencies)
        println("OZERO_INSTALLED_${label}_POLICY_TUN_CLEANUP_OK")
    }
}

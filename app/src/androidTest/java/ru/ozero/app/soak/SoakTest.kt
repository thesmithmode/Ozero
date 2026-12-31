package ru.ozero.app.soak

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import ru.ozero.commonvpn.OzeroVpnService
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginemasque.MasqueTransport
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.TrafficMode
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.singboxroom.entity.ProxyProfile

@RunWith(AndroidJUnit4::class)
class SoakTest {
    private val fixtures = SoakSubscriptionFixtures()

    @Test
    fun runSingboxTunSoak() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        Assume.assumeTrue("OZERO_SOAK must be 1", args.getString("OZERO_SOAK") == "1")

        val cyclesPerProtocol = args.getString("OZERO_SOAK_CYCLES")
            ?.toIntOrNull()
            ?: DEFAULT_CYCLES_PER_PROTOCOL
        require(cyclesPerProtocol in 1..MAX_CYCLES_PER_PROTOCOL)
        val requireReality = args.getString("OZERO_SOAK_REQUIRE_REALITY") == "1"
        val realityOnly = args.getString("OZERO_SOAK_REALITY_ONLY") == "1"
        val realityInput = realityInput(args, requireReality)
        val targetContext = instrumentation.targetContext
        val testContext = instrumentation.context
        check(VpnService.prepare(targetContext) == null) {
            "VPN consent was not granted to the soak APK"
        }
        val dependencies = EntryPointAccessors.fromApplication(
            targetContext.applicationContext,
            SoakTestEntryPoint::class.java,
        )
        fixtures.isolateSubscriptionFixtures(targetContext, dependencies)
        val profiles = prepareProfiles(dependencies, realityOnly, realityInput)
        dependencies.settingsRepository().setTrafficMode(TrafficMode.TUN)
        dependencies.settingsRepository().setManualEngine(EngineId.SINGBOX)
        dependencies.settingsRepository().setIpv6Enabled(false)
        dependencies.settingsRepository().setKillswitchEnabled(false)

        val successfulCycles = profiles.associateTo(linkedMapOf()) { it.protocol to 0 }
        var peakMemoryKb = 0L
        val startedAt = System.currentTimeMillis()
        Log.i(TAG, "start profiles=${profiles.size} cycles=$cyclesPerProtocol realityOnly=$realityOnly")
        try {
            profiles.forEach { soakProfile ->
                fixtures.selectProfile(dependencies.singboxDataStore(), soakProfile.profile)
                repeat(cyclesPerProtocol) { cycle ->
                    Log.i(
                        TAG,
                        "cycle protocol=${soakProfile.protocol} index=${cycle + 1}/$cyclesPerProtocol phase=start",
                    )
                    stopVpn(targetContext, dependencies.tunnelController())
                    startVpn(targetContext)
                    awaitConnected(dependencies.tunnelController())
                    if (soakProfile.protocol == "vless" && cycle == 0) {
                        refreshSelectedSubscriptionMetadata(
                            dependencies,
                            soakProfile.profile,
                            dependencies.tunnelController(),
                        )
                    }
                    assertSingboxCycleProbe(targetContext, testContext, soakProfile)
                    successfulCycles[soakProfile.protocol] =
                        successfulCycles.getValue(soakProfile.protocol) + 1
                    peakMemoryKb = maxOf(peakMemoryKb, currentMemoryKb())
                    stopVpn(targetContext, dependencies.tunnelController())
                    Log.i(
                        TAG,
                        "cycle protocol=${soakProfile.protocol} index=${cycle + 1}/$cyclesPerProtocol phase=done",
                    )
                }
            }
            if (!realityOnly) {
                exerciseAutoSelection(dependencies, profiles, targetContext, testContext)
            }
        } finally {
            runCatching { stopVpn(targetContext, dependencies.tunnelController()) }
            writeMetrics(
                targetContext,
                cyclesPerProtocol,
                successfulCycles,
                peakMemoryKb,
                System.currentTimeMillis() - startedAt,
            )
            Log.i(TAG, "finish successfulCycles=$successfulCycles")
        }

        check(successfulCycles.values.all { it == cyclesPerProtocol })
    }

    private suspend fun prepareProfiles(
        dependencies: SoakTestEntryPoint,
        realityOnly: Boolean,
        realityInput: SoakProfileInput?,
    ): List<SoakProfile> {
        return if (realityOnly) {
            listOf(fixtures.seedProfile(dependencies, requireNotNull(realityInput)))
        } else {
            val subscriptionProfiles = fixtures.loadSubscriptionProfiles(dependencies)
            buildList {
                add(subscriptionProfiles.getValue("vless"))
                realityInput?.let { add(fixtures.seedProfile(dependencies, it)) }
                add(subscriptionProfiles.getValue("vmess"))
                add(subscriptionProfiles.getValue("trojan"))
            }
        }
    }

    private suspend fun assertSingboxCycleProbe(
        targetContext: Context,
        testContext: Context,
        soakProfile: SoakProfile,
    ) {
        val probe = probeFromExternalUid(
            targetContext,
            testContext,
            soakProfile.targetUrl,
            soakProfile.expectedMarker,
        )
        check(probe.vpnTransport) { "external probe did not use Android VPN transport" }
        check(probe.httpCode in 200..299) {
            "external routed HTTP failed code=${probe.httpCode} stage=${probe.stage} " +
                "exceptionClass=${probe.exceptionClass} sanitizedMessage=${probe.sanitizedMessage} " +
                "elapsedMs=${probe.elapsedMs}"
        }
        check(probe.markerMatch) { "external routed HTTP returned an unexpected marker" }
    }

    private fun realityInput(args: android.os.Bundle, requireReality: Boolean): SoakProfileInput? =
        if (requireReality) {
            SoakProfileInput(
                "vless_reality",
                requireNotNull(args.getString("OZERO_SOAK_VLESS_REALITY")),
                requireNotNull(args.getString("OZERO_SOAK_REALITY_TARGET")),
                requireNotNull(args.getString("OZERO_SOAK_REALITY_MARKER")),
            )
        } else {
            null
        }

    private suspend fun exerciseAutoSelection(
        dependencies: SoakTestEntryPoint,
        profiles: List<SoakProfile>,
        targetContext: Context,
        testContext: Context,
    ) {
        Log.i(TAG, "auto-select phase=start")
        val expectedProfileIds = profiles.map { it.profile.id }.toSet()
        val candidateIds = dependencies.proxyProfileDao().getAllFlow().first().map { it.id }.toSet()
        check(candidateIds == expectedProfileIds && candidateIds.size >= 3) {
            "Auto-select fixture contamination: expected ${expectedProfileIds.size}, got ${candidateIds.size}"
        }
        fixtures.selectAutoProfile(dependencies.singboxDataStore())
        withUnavailableFirstCandidate(dependencies, profiles) {
            val direct = probeFromExternalUid(targetContext, testContext, VLESS_ONLY_TARGET, DEFAULT_MARKER)
            check(!direct.vpnTransport && direct.stage == "connect" && direct.exceptionClass == "ConnectException") {
                "First candidate must refuse direct connections before VPN startup"
            }
            val controller = dependencies.tunnelController()
            try {
                assertNoConnectionFailure(controller) {
                    startVpn(targetContext)
                    awaitStableConnection(controller, EngineId.SINGBOX)
                    assertExternalRoute(targetContext, testContext, VLESS_ONLY_TARGET, DEFAULT_MARKER)
                }
            } finally {
                stopVpn(targetContext, controller)
            }
        }
        startVpn(targetContext)
        awaitStableConnection(dependencies.tunnelController(), EngineId.SINGBOX)
        val probe = probeFromExternalUid(
            targetContext,
            testContext,
            DEFAULT_TARGET,
            DEFAULT_MARKER,
        )
        check(probe.vpnTransport) {
            "auto-select external probe did not use Android VPN transport"
        }
        check(probe.httpCode in 200..299) {
            "auto-select routed HTTP failed code=${probe.httpCode} stage=${probe.stage} " +
                "exceptionClass=${probe.exceptionClass} elapsedMs=${probe.elapsedMs}"
        }
        check(probe.markerMatch) { "auto-select routed HTTP returned an unexpected marker" }
        Log.i(TAG, "auto-select phase=done")
        exerciseEngineSwitching(dependencies)
        exerciseWifiRecovery(dependencies.tunnelController(), EngineId.SINGBOX, DEFAULT_TARGET, DEFAULT_MARKER)
        stopVpn(targetContext, dependencies.tunnelController())
    }

    @Test
    fun runMasqueTunSmoke() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        Assume.assumeTrue("OZERO_MASQUE_SMOKE must be 1", args.getString("OZERO_MASQUE_SMOKE") == "1")
        check(args.getString("OZERO_MASQUE_ACCEPT_TERMS") == "1") {
            "The operator must explicitly accept Cloudflare's terms before live registration"
        }
        val url = requireNotNull(args.getString("OZERO_MASQUE_SMOKE_URL"))
        val marker = requireNotNull(args.getString("OZERO_MASQUE_SMOKE_MARKER"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(VpnService.prepare(context) == null) { "VPN consent not granted" }
        val dependencies = EntryPointAccessors.fromApplication(
            context.applicationContext,
            SoakTestEntryPoint::class.java,
        )
        val settings = dependencies.settingsRepository()
        val controller = dependencies.tunnelController()
        val store = dependencies.masqueProfileStore()
        val runtime = dependencies.masqueRuntime()
        val original = settings.settings.first()
        val originalMasque = store.settings().first()
        check(originalMasque.profile == null && !originalMasque.corrupt) {
            "Run live registration on a clean test installation"
        }
        try {
            stopVpn(context, controller)
            store.save(runtime.register(acceptedTerms = true))
            settings.setTrafficMode(TrafficMode.TUN)
            settings.setManualEngine(EngineId.MASQUE)
            settings.setSplitMode(SplitTunnelMode.ALL)
            settings.setKillswitchEnabled(true)
            store.setAutoEnabled(true)
            store.setTransport(MasqueTransport.AUTO)
            repeat(3) {
                startVpn(context)
                awaitConnected(controller, EngineId.MASQUE, 90_000L)
                val probe = probeFromExternalUid(context, instrumentation.context, url, marker)
                check(probe.vpnTransport) { "MASQUE external probe is outside VPN" }
                check(probe.httpCode in 200..299 && probe.markerMatch) {
                    "MASQUE external routed probe failed: ${probe.stage} HTTP ${probe.httpCode}"
                }
                stopVpn(context, controller)
            }
        } finally {
            try {
                stopVpn(context, controller)
            } finally {
                store.clear()
                store.setTransport(originalMasque.transport)
                store.setAutoEnabled(originalMasque.autoEnabled)
                settings.setManualEngine(original.manualEngine)
                settings.setTrafficMode(original.trafficMode)
                settings.setSplitMode(original.splitMode)
                settings.setKillswitchEnabled(original.killswitchEnabled)
            }
        }
    }

    @Test
    fun runOperaTunSmoke() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        Assume.assumeTrue("OZERO_OPERA_SMOKE must be 1", args.getString("OZERO_OPERA_SMOKE") == "1")
        val url = requireNotNull(args.getString("OZERO_OPERA_SMOKE_URL"))
        val marker = requireNotNull(args.getString("OZERO_OPERA_SMOKE_MARKER"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(VpnService.prepare(context) == null) { "VPN consent not granted" }
        val dependencies = EntryPointAccessors.fromApplication(
            context.applicationContext,
            SoakTestEntryPoint::class.java,
        )
        val settings = dependencies.settingsRepository()
        val controller = dependencies.tunnelController()
        val original = settings.settings.first()
        try {
            stopVpn(context, controller)
            settings.setTrafficMode(TrafficMode.TUN)
            settings.setManualEngine(EngineId.OPERA)
            settings.setSplitMode(SplitTunnelMode.ALL)
            settings.setKillswitchEnabled(true)
            repeat(3) {
                startVpn(context)
                awaitConnected(controller, EngineId.OPERA, 105_000L)
                val probe = probeFromExternalUid(context, instrumentation.context, url, marker)
                check(probe.vpnTransport) { "Opera probe is outside the VPN" }
                check(probe.httpCode in 200..299 && probe.markerMatch) {
                    "Opera external TCP/DNS probe failed: ${probe.stage} HTTP ${probe.httpCode}"
                }
                stopVpn(context, controller)
            }
        } finally {
            stopVpn(context, controller)
            settings.setManualEngine(original.manualEngine)
            settings.setTrafficMode(original.trafficMode)
            settings.setSplitMode(original.splitMode)
            settings.setKillswitchEnabled(original.killswitchEnabled)
        }
    }

    @Test
    fun runGfVpnTunSmoke() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        Assume.assumeTrue("OZERO_GFVPN_SMOKE must be 1", args.getString("OZERO_GFVPN_SMOKE") == "1")
        val url = requireNotNull(args.getString("OZERO_GFVPN_SMOKE_URL"))
        val marker = requireNotNull(args.getString("OZERO_GFVPN_SMOKE_MARKER"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(ru.ozero.enginegfvpn.GfVpnBundledSdk.isAvailable(context)) { "Bundled gfVPN SDK is absent" }
        check(VpnService.prepare(context) == null) { "VPN consent not granted" }
        val dependencies = EntryPointAccessors.fromApplication(
            context.applicationContext,
            SoakTestEntryPoint::class.java,
        )
        val settings = dependencies.settingsRepository()
        val controller = dependencies.tunnelController()
        val original = settings.settings.first()
        try {
            stopVpn(context, controller)
            settings.setTrafficMode(TrafficMode.TUN)
            settings.setManualEngine(EngineId.GFVPN)
            settings.setSplitMode(SplitTunnelMode.ALL)
            settings.setIpv6Enabled(false)
            settings.setKillswitchEnabled(true)
            repeat(3) { cycle ->
                startVpn(context)
                awaitConnected(controller, EngineId.GFVPN, 540_000L)
                assertExternalRoute(context, instrumentation.context, url, marker)
                if (cycle == 0 && args.getString("OZERO_GFVPN_SMOKE_NETWORK_CHANGE") == "1") {
                    exerciseWifiRecovery(controller, EngineId.GFVPN, url, marker)
                }
                stopVpn(context, controller)
            }
        } finally {
            try {
                stopVpn(context, controller)
            } finally {
                settings.setManualEngine(original.manualEngine)
                settings.setTrafficMode(original.trafficMode)
                settings.setSplitMode(original.splitMode)
                settings.setIpv6Enabled(original.ipv6Enabled)
                settings.setKillswitchEnabled(original.killswitchEnabled)
            }
        }
    }

    private suspend fun CoroutineScope.refreshSelectedSubscriptionMetadata(
        dependencies: SoakTestEntryPoint,
        selectedProfile: ProxyProfile,
        controller: TunnelController,
    ) {
        val group = requireNotNull(dependencies.subscriptionGroupDao().getById(selectedProfile.groupId))
        val lifecycleViolation = async(start = CoroutineStart.UNDISPATCHED) {
            controller.state.first { it !is TunnelState.Connected }
        }
        try {
            check(fixtures.subscriptionUpdater().refresh(group).getOrThrow() == 3) {
                "active subscription refresh failed"
            }
            val selected = requireNotNull(dependencies.proxyProfileDao().getById(selectedProfile.id))
            check(selected.id == selectedProfile.id) { "active selected profile was replaced" }
            check(!selected.beanBlob.contentEquals(selectedProfile.beanBlob)) {
                "subscription refresh did not update the selected profile payload"
            }
            val transition = withTimeoutOrNull(RUNTIME_REFRESH_OBSERVATION_MS) { lifecycleViolation.await() }
            check(transition == null) { "display-only subscription refresh changed runtime state to $transition" }
        } finally {
            lifecycleViolation.cancel()
        }
        awaitConnected(controller)
    }

    private suspend fun exerciseEngineSwitching(dependencies: SoakTestEntryPoint) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val controller = dependencies.tunnelController()
        val settings = dependencies.settingsRepository()
        for (engine in listOf(EngineId.BYEDPI, EngineId.SINGBOX)) {
            settings.setManualEngine(engine)
            awaitStableConnection(controller, engine)
            awaitSwitchedRoute(controller, engine, instrumentation.targetContext, instrumentation.context)
            Log.i(TAG, "engine-switch engine=$engine phase=done")
        }
    }

    private suspend fun awaitSwitchedRoute(
        controller: TunnelController,
        engine: EngineId,
        context: Context,
        probeContext: Context,
    ) {
        repeat(SWITCH_ROUTE_ATTEMPTS) { attempt ->
            val probe = probeFromExternalUid(context, probeContext, DEFAULT_TARGET, DEFAULT_MARKER)
            val state = controller.state.value
            check(state is TunnelState.Connected && state.engineId == engine) {
                "VPN state changed during routed switch probe: $state"
            }
            check(probe.vpnTransport) { "Switch probe is outside VPN" }
            if (probe.httpCode in 200..299) {
                check(probe.markerMatch) { "Unexpected switch probe marker" }
                return
            }
            check(probe.httpCode == -1 && attempt < SWITCH_ROUTE_ATTEMPTS - 1) {
                "Engine $engine routed probe failed: ${probe.stage} ${probe.exceptionClass} HTTP ${probe.httpCode}"
            }
            Log.w(TAG, "engine-switch engine=$engine transient route error: ${probe.stage} ${probe.exceptionClass}")
            delay(NETWORK_POLL_MS)
        }
    }

    private suspend fun awaitStableConnection(controller: TunnelController, engine: EngineId) {
        withTimeout(ENGINE_SWITCH_TIMEOUT_MS) {
            var stableSince: Long? = null
            while (true) {
                val state = controller.state.value
                check(state !is TunnelState.Failed) { "Connection failed during switch to $engine: $state" }
                val ready = state is TunnelState.Connected &&
                    state.engineId == engine &&
                    controller.switching.value == null
                if (ready) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    val since = stableSince ?: now.also { stableSince = it }
                    if (now - since >= STABLE_CONNECTION_MS) break
                } else {
                    stableSince = null
                }
                delay(NETWORK_POLL_MS)
            }
        }
    }

    private suspend fun assertExternalRoute(
        context: Context,
        probeContext: Context,
        url: String,
        marker: String,
    ) {
        val probe = probeFromExternalUid(context, probeContext, url, marker)
        check(probe.vpnTransport) { "External probe is outside VPN" }
        check(probe.httpCode in 200..299 && probe.markerMatch) {
            "External route failed: ${probe.stage} HTTP ${probe.httpCode}"
        }
    }

    private suspend fun exerciseWifiRecovery(
        controller: TunnelController,
        engine: EngineId,
        url: String,
        marker: String,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val connectivity = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
        withTimeout(WIFI_CHANGE_TIMEOUT_MS) {
            while (!hasPhysicalWifi(connectivity)) delay(NETWORK_POLL_MS)
        }
        try {
            setWifi(false)
            withTimeout(WIFI_CHANGE_TIMEOUT_MS) {
                while (hasPhysicalWifi(connectivity)) delay(NETWORK_POLL_MS)
            }
        } finally {
            setWifi(true)
        }
        withTimeout(WIFI_CHANGE_TIMEOUT_MS) {
            while (!hasPhysicalWifi(connectivity)) delay(NETWORK_POLL_MS)
        }
        withTimeout(NETWORK_RECOVERY_TIMEOUT_MS) {
            while (true) {
                val probe = probeFromExternalUid(context, instrumentation.context, url, marker)
                val state = controller.state.value
                check(state !is TunnelState.Failed) { "VPN failed after physical network change: $state" }
                if (state is TunnelState.Connected &&
                    state.engineId == engine &&
                    probe.vpnTransport &&
                    probe.httpCode in 200..299 &&
                    probe.markerMatch
                ) {
                    break
                }
                delay(NETWORK_POLL_MS)
            }
        }
        Log.i(TAG, "network-recovery engine=$engine phase=done")
    }

    private fun hasPhysicalWifi(connectivity: ConnectivityManager): Boolean =
        connectivity.allNetworks.any { network ->
            val capabilities = connectivity.getNetworkCapabilities(network)
            capabilities != null &&
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }

    private fun setWifi(enabled: Boolean) {
        val command = if (enabled) "svc wifi enable" else "svc wifi disable"
        val output = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes() }
    }

    private fun startVpn(context: Context) {
        ContextCompat.startForegroundService(
            context,
            Intent(context, OzeroVpnService::class.java).setAction(OzeroVpnService.ACTION_START),
        )
    }

    private suspend fun awaitConnected(
        controller: TunnelController,
        engineId: EngineId = EngineId.SINGBOX,
        timeoutMs: Long = START_TIMEOUT_MS,
    ) {
        val state = withTimeout(timeoutMs) {
            controller.state.first { it is TunnelState.Connected || it is TunnelState.Failed }
        }
        check(state is TunnelState.Connected && state.engineId == engineId) {
            "$engineId failed to connect: $state"
        }
    }

    private suspend fun stopVpn(context: Context, controller: TunnelController) {
        if (controller.state.value is TunnelState.Idle) return
        context.startService(
            Intent(context, OzeroVpnService::class.java).setAction(OzeroVpnService.ACTION_STOP),
        )
        withTimeout(STOP_TIMEOUT_MS) {
            controller.state.first { it is TunnelState.Idle }
        }
    }

    private suspend fun probeFromExternalUid(
        callbackContext: Context,
        probeContext: Context,
        targetUrl: String,
        expectedMarker: String,
    ): ExternalProbeResult {
        val result = CompletableDeferred<ExternalProbeResult>()
        val resultAction = "$EXTERNAL_PROBE_RESULT_ACTION.${System.nanoTime()}"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                result.complete(
                    ExternalProbeResult(
                        httpCode = intent.getIntExtra(SoakExternalProbeReceiver.RESULT_HTTP_CODE, -1),
                        vpnTransport = intent.getBooleanExtra(
                            SoakExternalProbeReceiver.RESULT_VPN_TRANSPORT,
                            false,
                        ),
                        markerMatch = intent.getBooleanExtra(
                            SoakExternalProbeReceiver.RESULT_MARKER_MATCH,
                            false,
                        ),
                        stage = intent.getStringExtra(SoakExternalProbeReceiver.RESULT_STAGE) ?: "unknown",
                        exceptionClass = intent.getStringExtra(
                            SoakExternalProbeReceiver.RESULT_EXCEPTION_CLASS,
                        ) ?: "unknown",
                        sanitizedMessage = intent.getStringExtra(
                            SoakExternalProbeReceiver.RESULT_SANITIZED_MESSAGE,
                        ) ?: "none",
                        elapsedMs = intent.getLongExtra(SoakExternalProbeReceiver.RESULT_ELAPSED_MS, -1L),
                    ),
                )
            }
        }
        ContextCompat.registerReceiver(
            callbackContext,
            receiver,
            IntentFilter(resultAction),
            ContextCompat.RECEIVER_EXPORTED,
        )
        try {
            probeContext.sendBroadcast(
                Intent(probeContext, SoakExternalProbeReceiver::class.java)
                    .putExtra(SoakExternalProbeReceiver.EXTRA_URL, targetUrl)
                    .putExtra(SoakExternalProbeReceiver.EXTRA_EXPECTED_MARKER, expectedMarker)
                    .putExtra(SoakExternalProbeReceiver.EXTRA_RESULT_ACTION, resultAction)
                    .putExtra(
                        SoakExternalProbeReceiver.EXTRA_RESULT_PACKAGE,
                        callbackContext.packageName,
                    ),
            )
            return withTimeout(PROBE_TIMEOUT_MS) { result.await() }
        } finally {
            callbackContext.unregisterReceiver(receiver)
        }
    }

    private data class ExternalProbeResult(
        val httpCode: Int,
        val vpnTransport: Boolean,
        val markerMatch: Boolean,
        val stage: String,
        val exceptionClass: String,
        val sanitizedMessage: String,
        val elapsedMs: Long,
    )

    companion object {
        private const val DEFAULT_CYCLES_PER_PROTOCOL = 20
        private const val MAX_CYCLES_PER_PROTOCOL = 100
        private const val VLESS_ONLY_TARGET = "http://10.0.2.2:$UNAVAILABLE_PORT/ozero-soak-marker"
        private const val DEFAULT_TARGET = "http://10.0.2.2:18080/ozero-soak-marker"
        private const val DEFAULT_MARKER = "ozero-singbox-routed"
        private const val START_TIMEOUT_MS = 30_000L
        private const val ENGINE_SWITCH_TIMEOUT_MS = 90_000L
        private const val STABLE_CONNECTION_MS = 5_000L
        private const val SWITCH_ROUTE_ATTEMPTS = 3
        private const val WIFI_CHANGE_TIMEOUT_MS = 30_000L
        private const val NETWORK_RECOVERY_TIMEOUT_MS = 60_000L
        private const val NETWORK_POLL_MS = 500L
        private const val STOP_TIMEOUT_MS = 10_000L
        private const val PROBE_TIMEOUT_MS = 15_000L
        private const val RUNTIME_REFRESH_OBSERVATION_MS = 2_000L
        private const val EXTERNAL_PROBE_RESULT_ACTION = "ru.ozero.app.soak.EXTERNAL_PROBE_RESULT"
        private const val TAG = "SingboxSoak"
    }
}

private fun currentMemoryKb(): Long {
    val info = Debug.MemoryInfo()
    Debug.getMemoryInfo(info)
    return info.totalPss.toLong()
}

private fun writeMetrics(
    context: Context,
    cyclesPerProtocol: Int,
    successfulCycles: Map<String, Int>,
    peakMemoryKb: Long,
    durationMs: Long,
) {
    val output = requireNotNull(context.getExternalFilesDir(null)).resolve(METRICS_FILE)
    val successfulCyclesJson = successfulCycles.entries.joinToString(
        separator = ",",
        prefix = "{",
        postfix = "}",
    ) { (name, count) -> "\"$name\": $count" }
    output.writeText(
        """
        {
          "test": "SingboxTunSoak",
          "cycles_per_protocol": $cyclesPerProtocol,
          "successful_cycles": $successfulCyclesJson,
          "peak_memory_mb": ${peakMemoryKb / 1024.0},
          "duration_ms": $durationMs
        }
        """.trimIndent(),
    )
}

private const val METRICS_FILE = "soak-metrics.json"

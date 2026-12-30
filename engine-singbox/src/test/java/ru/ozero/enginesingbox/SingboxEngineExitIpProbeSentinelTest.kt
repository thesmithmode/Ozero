package ru.ozero.enginesingbox

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertTrue

class SingboxEngineExitIpProbeSentinelTest {

    private val source: String by lazy {
        File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/enginesingbox/SingboxEngine.kt",
        ).readText()
    }

    @Test
    fun `singbox exit ip probe uses local socks endpoint instead of direct app fetch`() {
        val source = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/enginesingbox/SingboxEngine.kt",
        ).readText()
        val configSource = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/enginesingbox/SingboxRuntimeConfig.kt",
        ).readText()
        val healthSource = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/enginesingbox/SingboxEngineHealth.kt",
        ).readText()

        assertTrue(
            source.contains("pendingSocksPort = probePort") &&
                source.contains("activeSocksPort = pendingSocksPort"),
            "TUN mode must keep the probe SOCKS port pending until sing-box runtime accepts startWithConfig.",
        )
        assertTrue(
            source.hasCallWithArgs("buildPendingConfig", "config", "probePort") &&
                configSource.hasCallWithArgs(
                    "ConfigBuilder.buildSingboxConfigFromCanonical",
                    "canonicalBean",
                    "probeSocksPort",
                    "config.dnsServers",
                    "config.ipv6Enabled",
                ) &&
                configSource.hasCallWithArgs(
                    "ConfigBuilder.buildSingboxAutoConfig",
                    "decoded.beans.take(MAX_AUTO_SELECT_OUTBOUNDS)",
                    "probeSocksPort",
                    "config.dnsServers",
                    "config.ipv6Enabled,",
                ) &&
                configSource.hasCallWithArgs(
                    "ConfigBuilder.buildProfileChainConfigFromCanonical",
                    "canonicalBean",
                    "wrappers.beans",
                    "probeSocksPort",
                    "config.dnsServers",
                    "config.ipv6Enabled",
                ),
            "All sing-box TUN configs must receive probeSocksPort so exit-IP probe uses the real outbound graph.",
        )
        assertTrue(
            source.contains(
                "override suspend fun exitNodeStrategy(socksPort: Int): ExitNodeStrategy = health.exitNodeStrategy()",
            ) &&
                healthSource.substringAfter("fun exitNodeStrategy()").substringBefore("private companion object")
                    .contains("ExitNodeStrategy.ViaSocks(\"127.0.0.1\", port)"),
            "exitNodeStrategy for sing-box must route HTTP probe through the active local SOCKS endpoint.",
        )
    }

    @Test
    fun `singbox tun attach publishes socks port only after runtime health succeeds`() {
        val source = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/enginesingbox/SingboxEngine.kt",
        ).readText()

        val attachBlock = source.substringAfter("override suspend fun attachTun")
            .substringBefore("override suspend fun stop")
        val healthIdx = attachBlock.indexOf("runtimeRunning")
        val activeIdx = attachBlock.indexOf("activeSocksPort = pendingSocksPort")
        assertTrue(
            healthIdx >= 0 && activeIdx > healthIdx,
            "attachTun must check runtime health before publishing activeSocksPort, " +
                "otherwise exit-IP probe can use stale port",
        )
        assertTrue(
            attachBlock.contains("state.clearRuntimeState()") &&
                attachBlock.contains(
                    "return@runCatching TunAttachResult.Failure(\"sing-box runtime failed to start\")",
                ),
            "failed runtime health must clear pending/active SOCKS state before exitNodeStrategy can observe it",
        )
    }

    @Test
    fun `singbox clears active socks port on process death only`() {
        val source = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/enginesingbox/SingboxEngine.kt",
        ).readText()
        val connectionSource = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/enginesingbox/SingboxServiceConnection.kt",
        ).readText()
        val bindingSource = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/enginesingbox/SingboxServiceBinding.kt",
        ).readText()
        val stateSource = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/enginesingbox/SingboxRuntimeState.kt",
        ).readText()
        assertTrue(
            stateSource.substringAfter("fun clearRuntimeState()").substringBefore("fun isCurrentLifecycle")
                .contains("activeSocksPort = 0"),
            "SingboxEngine must have one runtime-state cleanup path for stale activeSocksPort",
        )
        assertTrue(
            source.contains(
                "private val binding = SingboxServiceBinding(\n" +
                    "        context, engineScope, state, ::releaseDisconnectedSession, onProcessDied,\n    )",
            ) &&
                source.contains("binding.bindOrFail()") &&
                bindingSource.substringAfter("fun bindOrFail()").substringBefore("fun close()")
                    .contains("SingboxServiceConnection(connectionId, latch, this)") &&
                bindingSource.contains("override fun clearRuntimeState() = state.clearRuntimeState()") &&
                connectionSource.substringAfter("IBinder.DeathRecipient {")
                    .substringBefore("host.deathRecipient = recipient")
                    .contains("host.clearRuntimeState()"),
            "DeathRecipient must clear activeSocksPort when :engine_singbox dies",
        )
        assertTrue(
            connectionSource.substringAfter("onServiceDisconnected").substringBefore("onBindingDied")
                .contains("handleDisconnect(\"serviceDisconnected\""),
            "onServiceDisconnected must use the shared disconnect handler",
        )
        assertTrue(
            connectionSource.substringAfter("onBindingDied").substringBefore("private fun handleDisconnect")
                .contains("handleDisconnect(\"bindingDied\""),
            "onBindingDied must use the shared disconnect handler",
        )
        assertTrue(
            connectionSource.substringAfter("private fun handleDisconnect").substringBefore("private companion object")
                .contains("host.clearRuntimeState()"),
            "the disconnect handler must clear activeSocksPort",
        )
    }

    @Test
    fun `singbox stops proxy runtime when readiness exits before publication`() {
        val source = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/enginesingbox/SingboxEngine.kt",
        ).readText()

        val startProxyBlock = source.substringAfter("private suspend fun startProxyMode")
            .substringBefore("override suspend fun attachTun")
        val startIdx = startProxyBlock.indexOf("p.startProxyMode(attemptedOwnerId, json, localProtector)")
        val cleanupIdx = startProxyBlock.indexOf(
            "if (runtimeStartAttempted) stopRuntimeAfterFailedReadiness(p, attemptedOwnerId)",
        )
        val cancelIdx = startProxyBlock.indexOf("if (it is CancellationException) throw it")
        assertTrue(
            startIdx >= 0 && cleanupIdx > startIdx && cancelIdx > cleanupIdx,
            "proxy mode must stop remote runtime on readiness cancellation before propagating cancellation",
        )
    }

    @Test
    fun `failed remote start does not publish attempted owner before binder returns`() {
        val startProxyBlock = source.substringAfter("private suspend fun startProxyMode")
            .substringBefore("override suspend fun attachTun")
        val proxyCallIdx = startProxyBlock.indexOf("p.startProxyMode(attemptedOwnerId, json, localProtector)")
        val proxyOwnerIdx = startProxyBlock.indexOf("runtimeOwnerId = attemptedOwnerId")
        val proxyCleanupIdx = startProxyBlock.indexOf(
            "if (runtimeStartAttempted) stopRuntimeAfterFailedReadiness(p, attemptedOwnerId)",
        )

        val attachBlock = source.substringAfter("override suspend fun attachTun")
            .substringBefore("private fun stopRuntimeAfterFailedReadiness")
        val attachCallIdx = attachBlock.indexOf(
            "p.startWithConfig(attemptedOwnerId, transportPfd, json, localProtector)",
        )
        val attachOwnerIdx = attachBlock.indexOf("runtimeOwnerId = attemptedOwnerId")
        val attachCleanupIdx = attachBlock.indexOf(
            "if (runtimeStartAttempted) stopRuntimeAfterFailedReadiness(p, attemptedOwnerId)",
        )

        assertTrue(
            proxyCallIdx >= 0 && proxyOwnerIdx > proxyCallIdx && proxyCleanupIdx > proxyCallIdx,
            "proxy start must preserve the active owner until Binder returns, " +
                "while failed-attempt cleanup uses attemptedOwnerId",
        )
        assertTrue(
            attachCallIdx >= 0 && attachOwnerIdx > attachCallIdx && attachCleanupIdx > attachCallIdx,
            "TUN attach must preserve the active owner until Binder returns, " +
                "while failed-attempt cleanup uses attemptedOwnerId",
        )
    }

    @Test
    fun `singbox stop waits for remote stop before close`() {
        val source = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/enginesingbox/SingboxEngine.kt",
        ).readText()

        val stopBlock = source.substringAfter("override suspend fun stop()")
            .substringBefore("override fun stopTimeoutMs()")
        val stopIdx = stopBlock.indexOf("stopAndWait(runtimeOwnerId, REMOTE_STOP_TIMEOUT_MS)")
        val closeIdx = stopBlock.indexOf("close()")
        assertTrue(
            stopIdx >= 0 && closeIdx > stopIdx,
            "SingboxEngine.stop must wait for remote runtime stop before unbind/close " +
                "to avoid rapid restart racing old libbox",
        )
        assertTrue(
            source.contains("override fun stopTimeoutMs(): Long = ENGINE_STOP_TIMEOUT_MS"),
            "SingboxEngine stop timeout must exceed remote stopAndWait timeout " +
                "so ChainOrchestrator does not cancel it early",
        )
    }

    @Test
    fun `singbox ignores stale service callbacks and attach generations`() {
        val stateSource = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/enginesingbox/SingboxRuntimeState.kt",
        ).readText()
        val bindingSource = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/enginesingbox/SingboxServiceBinding.kt",
        ).readText()
        val connectionSource = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/enginesingbox/SingboxServiceConnection.kt",
        ).readText()
        assertTrue(stateSource.contains("val lifecycleMutex = Mutex()"))
        assertTrue(stateSource.contains("val lifecycleGeneration = AtomicLong(0)"))
        assertTrue(stateSource.contains("val connectionGeneration = AtomicLong(0)"))
        assertTrue(source.contains("private val lifecycleMutex = state.lifecycleMutex"))
        assertTrue(source.contains("private val lifecycleGeneration = state.lifecycleGeneration"))
        assertTrue(
            bindingSource.contains("state.connectionGeneration.get() == generation && serviceConn === connection"),
        )
        assertTrue(
            connectionSource.substringAfter("IBinder.DeathRecipient {")
                .substringBefore("host.deathRecipient = recipient")
                .contains("host.isCurrentConnection(connectionId, connection)"),
        )
        assertTrue(source.contains("isCurrentLifecycle(generation)"))
        assertTrue(source.contains("lifecycleGeneration.incrementAndGet()"))
    }

    @Test
    fun `singbox serializes attach and stop around remote native lifecycle`() {
        val attachBlock = source.substringAfter("override suspend fun attachTun")
            .substringBefore("private fun stopRuntimeAfterFailedReadiness")
        val stopBlock = source.substringAfter("override suspend fun stop()")
            .substringBefore("override fun stopTimeoutMs")

        assertTrue(attachBlock.contains("lifecycleMutex.withLock"))
        assertTrue(stopBlock.contains("lifecycleMutex.withLock"))
        assertTrue(stopBlock.contains("p.stopAndWait(runtimeOwnerId, REMOTE_STOP_TIMEOUT_MS)"))
    }
}

private fun String.hasCallWithArgs(call: String, vararg args: String): Boolean {
    val compact = filterNot { it.isWhitespace() }.replace(",)", ")")
    val expected = "$call(${args.joinToString(",")})".filterNot { it.isWhitespace() }.replace(",)", ")")
    return compact.contains(expected)
}

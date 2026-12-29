package ru.ozero.commonvpn

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VpnServiceLifecycleContractTest {

    private val source by lazy {
        val moduleRoot = File(System.getProperty("user.dir") ?: ".")
        val f = File(moduleRoot, "src/main/java/ru/ozero/commonvpn/OzeroVpnService.kt")
        assertTrue(f.exists(), "OzeroVpnService.kt не найден: $f")
        f.readText()
    }

    @Test
    fun `onDestroy не блокирует Main и закрывает TUN после shutdown`() {
        val destroy = source.substringAfter("override fun onDestroy()")
            .substringBefore("private fun releaseInstanceResources")
        val release = source.substringAfter("private fun releaseInstanceResources")
        assertFalse(destroy.contains("runBlocking"))
        assertTrue(destroy.contains("ServiceTeardownBarrier.launchTracked"))
        assertTrue(destroy.contains("releaseInstanceResources()"))
        assertTrue(release.contains("tunFdRef.getAndSet(null)?.close()"))
    }

    @Test
    fun `socketProtector освобождается после performShutdown`() {
        val destroy = source.substringAfter("override fun onDestroy()")
            .substringBefore("private fun releaseInstanceResources")
        val release = source.substringAfter("private fun releaseInstanceResources")
        val shutdownIdx = destroy.indexOf("performShutdown(callStopSelf = false)")
        val releaseIdx = destroy.lastIndexOf("releaseInstanceResources()")
        assertTrue(shutdownIdx >= 0 && releaseIdx > shutdownIdx)
        assertTrue(release.contains("VpnSocketProtectorHolder.unbind"))
    }

    @Test
    fun `performShutdown cancels start job before engine stop pass`() {
        val coordinator = File(
            File(System.getProperty("user.dir") ?: "."),
            "src/main/java/ru/ozero/commonvpn/ShutdownCoordinator.kt",
        ).readText()
        val performShutdownBody = coordinator.substringAfter("suspend fun performShutdown")
            .substringBefore("    private fun recordSessionEnd")
        val cancelIdx = performShutdownBody.indexOf("cancelStartBeforeStopPass(interruptedStartup)")
        val stopIdx = performShutdownBody.indexOf("chainOrchestrator.stop()")
        assertTrue(
            cancelIdx > 0 && stopIdx > 0 && cancelIdx < stopIdx,
            "performShutdown обязан cancel/join startJobRef до chainOrchestrator.stop, иначе attachTun " +
                "может завершиться после единственного stop pass.",
        )
        assertTrue(
            coordinator.contains("val interruptedStartup = state.startJobRef.getAndSet(null)") &&
                coordinator.contains("interruptedStartup = interruptedStartup,") &&
                coordinator.contains("startJob.cancelAndJoin()"),
            "shutdown path должен забирать startJobRef и ждать отмену старта до stop pass.",
        )
    }

    @Test
    fun `attachTun success during stopping rolls back custom tun engine`() {
        val runtime = File(
            File(System.getProperty("user.dir") ?: "."),
            "src/main/java/ru/ozero/commonvpn/StartChainRuntime.kt",
        ).readText()
        assertTrue(runtime.contains("TunAttachResult.Success ->"))
        assertTrue(runtime.contains("is TunAttachResult.Failure"))
        val successBody = runtime.substringAfter("TunAttachResult.Success ->")
            .substringBefore("is TunAttachResult.Failure")
        assertTrue(
            successBody.contains("state.stopping.get()") &&
                successBody.contains("deps.chainOrchestrator.stop()") &&
                successBody.contains("state.tunFdRef.getAndSet(null)?.close()") &&
                successBody.contains("false"),
            "attachTun Success обязан проверять stopping и откатывать custom TUN engine, " +
                "если shutdown начался во время attachTun.",
        )
    }

    @Test
    fun `logActiveExternalVpn пропускает собственный VPN через ownerUid guard — no self-false-positive`() {
        assertTrue(
            source.contains("isOwnVpnNetwork(caps, myUid)") && source.contains("caps.ownerUid"),
            "logActiveExternalVpn обязана пропускать собственный VPN через caps.ownerUid == myUid() " +
                "(API 29+). Без этого Ozero детектит свой же VPN как 'external' при engine-switch " +
                "→ лишние 750ms задержки при каждом перезапуске. Добавь: " +
                "if (Build.VERSION.SDK_INT >= 29 && caps.ownerUid == myUid) continue",
        )
    }

    @Test
    fun `pipeline_stop защищён timeout-ом в shutdown path`() {
        val onDestroyBody = source.substringAfter("override fun onDestroy")
            .substringBefore("\n}\n")
        assertFalse(
            onDestroyBody.contains("runBlocking { pipeline.stop()") ||
                Regex("runBlocking\\s*\\{\\s*pipeline\\.stop\\(\\)\\s*\\}").containsMatchIn(onDestroyBody),
            "Нельзя `runBlocking { pipeline.stop() }` без timeout — ANR на Main thread. " +
                "Используй withTimeoutOrNull или Thread+join+timeout.",
        )
    }
}

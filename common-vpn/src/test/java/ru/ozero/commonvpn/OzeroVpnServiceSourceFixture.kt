package ru.ozero.commonvpn

import java.io.File
import kotlin.test.assertTrue

abstract class OzeroVpnServiceSourceFixture {
    protected val source by lazy {
        val moduleRoot = File(System.getProperty("user.dir") ?: ".")
        val f = File(moduleRoot, "src/main/java/ru/ozero/commonvpn/OzeroVpnService.kt")
        assertTrue(f.exists(), "OzeroVpnService.kt не найден: $f")
        f.readText()
    }

    protected val startSequenceSource by lazy {
        val moduleRoot = File(System.getProperty("user.dir") ?: ".")
        val f = File(moduleRoot, "src/main/java/ru/ozero/commonvpn/StartSequenceCoordinator.kt")
        assertTrue(f.exists(), "StartSequenceCoordinator.kt не найден: $f")
        f.readText()
    }

    protected val tunSource by lazy {
        File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/commonvpn/StartTunEstablisher.kt",
        ).readText()
    }

    protected val preflightSource by lazy {
        File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/commonvpn/StartCandidatePreflight.kt",
        ).readText()
    }

    protected val actionDispatcherSource by lazy {
        val moduleRoot = File(System.getProperty("user.dir") ?: ".")
        val f = File(moduleRoot, "src/main/java/ru/ozero/commonvpn/OzeroVpnServiceActionDispatcher.kt")
        assertTrue(f.exists(), "OzeroVpnServiceActionDispatcher.kt не найден: $f")
        f.readText()
    }

    protected val startCoordinatorSource by lazy {
        val moduleRoot = File(System.getProperty("user.dir") ?: ".")
        val f = File(moduleRoot, "src/main/java/ru/ozero/commonvpn/OzeroVpnServiceStartCoordinator.kt")
        assertTrue(f.exists(), "OzeroVpnServiceStartCoordinator.kt missing: $f")
        f.readText()
    }

    protected val statsLoggerSource by lazy {
        val moduleRoot = File(System.getProperty("user.dir") ?: ".")
        val f = File(moduleRoot, "src/main/java/ru/ozero/commonvpn/TunnelStatsLogger.kt")
        assertTrue(f.exists(), "TunnelStatsLogger.kt не найден: $f")
        f.readText()
    }

    protected val helperSource by lazy {
        val moduleRoot = File(System.getProperty("user.dir") ?: ".")
        val f = File(moduleRoot, "src/main/java/ru/ozero/commonvpn/TunBuilderHelper.kt")
        assertTrue(f.exists(), "TunBuilderHelper.kt не найден: $f")
        f.readText()
    }

    protected val shutdownSource by lazy {
        val moduleRoot = File(System.getProperty("user.dir") ?: ".")
        val f = File(moduleRoot, "src/main/java/ru/ozero/commonvpn/ShutdownCoordinator.kt")
        assertTrue(f.exists(), "ShutdownCoordinator.kt не найден: $f")
        f.readText()
    }
}

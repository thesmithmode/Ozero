package ru.ozero.commonvpn.split

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertTrue

class SplitTunnelVpnServiceSentinelTest {

    private val startSequenceSource by lazy {
        val f = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/commonvpn/StartSequenceCoordinator.kt",
        )
        assertTrue(f.exists(), "StartSequenceCoordinator.kt не найден: $f")
        f.readText()
    }

    private val helperSource by lazy {
        val f = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/commonvpn/TunBuilderHelper.kt",
        )
        assertTrue(f.exists(), "TunBuilderHelper.kt не найден: $f")
        f.readText()
    }

    private val readSplitConfigBlock by lazy {
        require("private suspend fun readSplitConfig(" in startSequenceSource) {
            "anchor 'private suspend fun readSplitConfig(' исчез — обнови sentinel"
        }
        require("private suspend fun awaitEngineReady(" in startSequenceSource) {
            "anchor 'private suspend fun awaitEngineReady(' исчез — обнови sentinel"
        }
        startSequenceSource.substringAfter("private suspend fun readSplitConfig(")
            .substringBefore("private suspend fun awaitEngineReady(")
    }

    private val tunBlock by lazy {
        val source = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/commonvpn/StartTunEstablisher.kt",
        ).readText()
        require("suspend fun establishTunForEngine(" in source)
        require("private fun captureTunIfaceName(" in source)
        source.substringAfter("suspend fun establishTunForEngine(")
            .substringBefore("private fun captureTunIfaceName(")
    }

    private val buildTunBlock by lazy {
        require("fun buildTunBuilder(" in helperSource) {
            "anchor 'fun buildTunBuilder(' исчез в TunBuilderHelper — обнови sentinel"
        }
        require("private fun applyLockdown" in helperSource) {
            "anchor 'private fun applyLockdown' исчез в TunBuilderHelper — обнови sentinel"
        }
        helperSource.substringAfter("fun buildTunBuilder(")
            .substringBefore("private fun applyLockdown")
    }

    @Test
    fun `readSplitConfig читает allowlist только в ALLOWLIST режиме`() {
        val allowlistBlock = readSplitConfigBlock.substringBefore("val blocklist")
        assertTrue(
            allowlistBlock.contains("mode == ") && allowlistBlock.contains("ALLOWLIST"),
            "allowlist должен читаться только при mode == ALLOWLIST",
        )
    }

    @Test
    fun `readSplitConfig читает blocklist только в BLOCKLIST режиме`() {
        val blocklistBlock = readSplitConfigBlock.substringAfter("val blocklist")
        assertTrue(
            blocklistBlock.contains("mode == ") && blocklistBlock.contains("BLOCKLIST"),
            "blocklist должен читаться только при mode == BLOCKLIST",
        )
    }

    @Test
    fun `readSplitConfig отказывает при timeout allowlist`() {
        val allowlistBlock = readSplitConfigBlock.substringBefore("val blocklist")
        assertTrue(
            allowlistBlock.contains("readStartupSetting") && allowlistBlock.contains("r ?: return null"),
            "Неизвестный allowlist не должен заменяться пустым списком",
        )
    }

    @Test
    fun `readSplitConfig отказывает при timeout blocklist`() {
        val blocklistBlock = readSplitConfigBlock.substringAfter("val blocklist")
        assertTrue(
            blocklistBlock.contains("readStartupSetting") && blocklistBlock.contains("r ?: return null"),
            "Неизвестный blocklist не должен заменяться пустым списком",
        )
    }

    @Test
    fun `establishTunForEngine использует excludeSelf = true для всех движков`() {
        assertTrue(
            tunBlock.contains("excludeSelf = true"),
            "excludeSelf обязан быть true для всех движков без исключений — " +
                "без addDisallowedApplication Android не активирует per-app VPN mode " +
                "и трафик самого приложения попадает в TUN, ломая инициализацию движков " +
                "(особенно WARP AWG). Регрессия commit 5a8089dd: условный excludeSelf для WARP " +
                "ради IP-probe сломал split tunnel ALL mode.",
        )
    }

    @Test
    fun `common-vpn не знает про конкретные движки в split tunnel логике`() {
        assertTrue(
            !tunBlock.contains("EngineId.WARP") &&
                !tunBlock.contains("EngineId.BYEDPI") &&
                !tunBlock.contains("EngineId.URNETWORK"),
            "establishTunForEngine не должен ссылаться на конкретные EngineId — " +
                "common-vpn — VPN core инфраструктура, не должен знать про детали движков " +
                "(нарушение модульности и low coupling). Engine-specific поведение " +
                "(IP-probe, capabilities) выражается через EnginePlugin contract.",
        )
    }

    @Test
    fun `buildTunBuilder не имеет параметра engineId — self traffic stays in VPN`() {
        val sig = helperSource.substringAfter("fun buildTunBuilder(")
            .substringBefore("): VpnService.Builder")
        assertTrue(
            !sig.contains("engineId"),
            "buildTunBuilder не должен принимать engineId — self traffic must stay covered by VPN policy",
        )
    }

    @Test
    fun `buildTunBuilder исключает приложение из local proxy TUN policy`() {
        assertTrue(
            buildTunBlock.contains("excludeSelf = true"),
            "buildTunBuilder обязан вызывать addDisallowedApplication(packageName) для local proxy app UID",
        )
    }
}

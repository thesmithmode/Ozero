package ru.ozero.app.ui

import org.junit.jupiter.api.Test
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import java.io.File
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MainScreenUrnetworkTogglesSentinelTest {

    private val mainScreenSource: String by lazy { locateFile(MAIN_SCREEN).readText() }
    private val sharedHomeSource: String by lazy { locateFile(SHARED_HOME).readText() }
    private val sharedLayoutSource: String by lazy { locateFile(SHARED_LAYOUT).readText() }
    private val exitNodeSource: String by lazy { locateFile(EXIT_NODE).readText() }
    private val engineSettingsSource: String by lazy { locateFile(ENGINE_SETTINGS).readText() }
    private val stringsSource: String by lazy { locateFile(STRINGS_RU).readText() }

    @Test
    fun `isUrnetworkVisibleInMain true для manualEngine=URNETWORK независимо от tunnelState`() {
        assertTrue(isUrnetworkVisibleInMain(TunnelState.Idle, manualEngine = EngineId.URNETWORK))
    }

    @Test
    fun `isUrnetworkVisibleInMain false для Idle без manualEngine`() {
        assertFalse(isUrnetworkVisibleInMain(TunnelState.Idle, manualEngine = null))
        assertFalse(isUrnetworkVisibleInMain(TunnelState.Idle, manualEngine = EngineId.BYEDPI))
        assertFalse(isUrnetworkVisibleInMain(TunnelState.Idle, manualEngine = EngineId.WARP))
    }

    @Test
    fun `isUrnetworkVisibleInMain true для Connected URnetwork без manualEngine`() {
        assertTrue(
            isUrnetworkVisibleInMain(
                TunnelState.Connected(EngineId.URNETWORK, socksPort = 0),
                manualEngine = null,
            ),
        )
    }

    @Test
    fun `isUrnetworkVisibleInMain false для Connected другого движка без manualEngine`() {
        assertFalse(
            isUrnetworkVisibleInMain(
                TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080),
                manualEngine = null,
            ),
        )
    }

    @Test
    fun `MainScreen НЕ содержит UrnetworkMainToggleSection`() {
        val occurrences = Regex("""UrnetworkMainToggleSection""").findAll(mainScreenSource).count()
        assertTrue(
            occurrences == 0,
            "MainScreen не должен рендерить отдельную секцию тумблеров — тумблеры живут в engine settings",
        )
    }

    @Test
    fun `MainScreen НЕ ссылается на main_toggle_fixed_ip или main_toggle_enhanced_anonymization`() {
        assertFalse(
            mainScreenSource.contains("main_toggle_fixed_ip"),
            "MainScreen не должен использовать main_toggle_fixed_ip — string удалён",
        )
        assertFalse(
            mainScreenSource.contains("main_toggle_enhanced_anonymization"),
            "MainScreen не должен использовать main_toggle_enhanced_anonymization — string удалён",
        )
    }

    @Test
    fun `strings xml НЕ содержит main_toggle_ строк`() {
        assertFalse(
            stringsSource.contains("\"main_toggle_fixed_ip\""),
            "main_toggle_fixed_ip удалён из strings.xml",
        )
        assertFalse(
            stringsSource.contains("\"main_toggle_enhanced_anonymization\""),
            "main_toggle_enhanced_anonymization удалён из strings.xml",
        )
    }

    @Test
    fun `IpInfoCard принимает urnetworkPeerCount параметр`() {
        assertTrue(
            mainScreenSource.contains("urnetworkPeerCount: Int? = null"),
            "IpInfoCard обязан принимать urnetworkPeerCount — peer count встроен в выходной узел",
        )
        assertTrue(
            mainScreenSource.contains("urnetworkSearchSeconds: Int? = null"),
            "IpInfoCard обязан принимать urnetworkSearchSeconds — для индикатора поиска",
        )
    }

    @Test
    fun `IpInfoCard разделён на две колонки — выходной узел слева, пиры справа`() {
        val peerColumn = exitNodeSource.substringAfter("if (peerTitle != null)").substringBefore("} else {")
        assertTrue(
            mainScreenSource.contains("HomeIpCard("),
            "IpInfoCard обязан рендерить выходной узел через общий HomeIpCard",
        )
        assertTrue(
            sharedHomeSource.contains("peerTitle = model.peer?.title") &&
                sharedHomeSource.contains("text = peer.value") &&
                sharedHomeSource.contains("Modifier.testTag(peer.tag)") &&
                peerColumn.contains("Modifier.weight(1f)") &&
                peerColumn.contains("text = peerTitle") &&
                peerColumn.contains("peers()"),
            "Общая карточка обязана рендерить число пиров в правой колонке",
        )
        assertTrue(
            mainScreenSource.contains("engine_status_peers_title"),
            "Правая колонка обязана использовать заголовок engine_status_peers_title",
        )
    }

    @Test
    fun `общая карточка показывает данные URnetwork также в auto-mode`() {
        val screen = section(mainScreenSource, "internal fun ExpertMainContent(", "private fun expertStatusModel(")
        val model = section(mainScreenSource, "private fun expertStatusModel(", "internal fun resolveUiSelectedEngine(")
        val ipModel = section(model, "ip = if (visualConnected) {", "\n        } else {")
        val layout = section(sharedLayoutSource, "internal fun SharedHomeScreen(", "private fun CompactHomeLayout(")
        val compact = section(sharedLayoutSource, "private fun CompactHomeLayout(", "private fun RegularHomeLayout(")
        val regular = section(sharedLayoutSource, "private fun RegularHomeLayout(", "private fun HomeCards(")
        val cards = section(sharedLayoutSource, "private fun HomeCards(", "private fun HomePowerPlacement(")
        assertTrue(
            screen.contains("cards = expertStatusModel(") &&
                model.contains(
                    "val urnetworkActive = isUrnetworkVisibleInMain(" +
                        "state.tunnelState, state.switching, state.manualEngine)",
                ) &&
                ipModel.contains("ipInfoModel(") &&
                ipModel.contains("urnetworkPeerCount = if (urnetworkActive) state.urnetworkPeerCount else null") &&
                ipModel.contains(
                    "urnetworkSearchSeconds = if (urnetworkActive) state.urnetworkPeerSearchSeconds else null",
                ),
            "Данные пиров и время поиска должны передаваться в модель карточки только при активном URnetwork",
        )
        assertTrue(
            layout.contains("CompactHomeLayout(scrollState, status, power, cards, dock, engineSelector)") &&
                layout.contains(
                    "RegularHomeLayout(scrollState, status, power, cards, dock, engineSliderVisible, engineSelector)",
                ) &&
                compact.contains("HomeCards(cards, compact = true)") &&
                regular.contains("HomeCards(cards, compact = false)") &&
                cards.contains("ip = cards.ip") &&
                sharedHomeSource.contains("if (ip != null) HomeIpCard(ip,"),
            "Модель карточки должна доходить до общей карточки в обоих вариантах экрана",
        )
    }

    private fun section(source: String, start: String, end: String): String {
        val startIndex = source.indexOf(start)
        assertTrue(startIndex >= 0, "Не найдено начало: $start")
        val endIndex = source.indexOf(end, startIndex + start.length)
        assertTrue(endIndex >= 0, "Не найден конец: $end")
        return source.substring(startIndex, endIndex)
    }

    @Test
    fun `UrnetworkEngineSettingsScreen имеет toggle усиленной анонимизации`() {
        assertTrue(
            engineSettingsSource.contains("urnetwork_enhanced_anonymization"),
            "UrnetworkEngineSettingsScreen обязан использовать строку urnetwork_enhanced_anonymization",
        )
        assertTrue(
            engineSettingsSource.contains("onToggleAllowDirect"),
            "UrnetworkEngineSettingsScreen обязан прокидывать onToggleAllowDirect callback",
        )
    }

    @Test
    fun `MainScreenTestTags НЕ содержит URNETWORK_TOGGLE_ констант`() {
        val tagsSource = locateFile("shared-ui/src/main/kotlin/ru/ozero/app/ui/MainScreenTestTags.kt").readText()
        assertFalse(
            tagsSource.contains("URNETWORK_TOGGLE_FIXED_IP"),
            "URNETWORK_TOGGLE_FIXED_IP удалён — тумблер не на main",
        )
        assertFalse(
            tagsSource.contains("URNETWORK_TOGGLE_ANONYMIZATION"),
            "URNETWORK_TOGGLE_ANONYMIZATION удалён — тумблер не на main",
        )
        assertFalse(
            tagsSource.contains("URNETWORK_TOGGLES"),
            "URNETWORK_TOGGLES удалён — секция не на main",
        )
    }

    private fun locateFile(relative: String): File {
        val repoRoot = locateRepoRoot()
        val file = File(repoRoot, relative)
        check(file.isFile) { "$relative не найден: ${file.absolutePath}" }
        return file
    }

    private fun locateRepoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(5) {
            if (File(dir, "settings.gradle.kts").isFile) return dir
            dir = dir.parentFile ?: return@repeat
        }
        error("repo root (settings.gradle.kts) не найден")
    }

    private companion object {
        const val MAIN_SCREEN = "app/src/main/java/ru/ozero/app/ui/MainScreen.kt"
        const val SHARED_HOME = "shared-ui/src/main/kotlin/ru/ozero/app/ui/components/HomeStatus.kt"
        const val SHARED_LAYOUT = "shared-ui/src/main/kotlin/ru/ozero/app/ui/components/HomeLayout.kt"
        const val EXIT_NODE = "shared-ui/src/main/kotlin/ru/ozero/app/ui/components/ExitNodeCard.kt"
        const val ENGINE_SETTINGS =
            "app/src/main/java/ru/ozero/app/ui/settings/engines/UrnetworkEngineSettingsScreen.kt"
        const val STRINGS_RU = "app/src/main/res/values/strings.xml"
    }
}

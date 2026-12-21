package ru.ozero.app.ui

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MainScreenDockSentinelTest {

    private val source: String by lazy { locateMainScreen().readText() }

    @Test
    fun `main screen always exposes engine controls and the full dock`() {
        assertFalse(source.contains("SimpleMainContent"))
        assertFalse(source.contains("simpleDockTabs"))
        assertTrue(extractFunBody(source, "MainScreen").contains("ExpertMainContent("))
    }

    @Test
    fun `expertDockTabs содержит DOCK_TAB_SERVERS и DOCK_TAB_SPLIT_TUNNEL`() {
        val body = extractFunBody(source, "expertDockTabs")
        assertTrue(
            body.contains("DOCK_TAB_SERVERS"),
            "expertDockTabs обязана содержать DOCK_TAB_SERVERS (вкладка Параметры) — в экспертном режиме она видна",
        )
        assertTrue(
            body.contains("DOCK_TAB_SPLIT_TUNNEL"),
            "expertDockTabs обязана содержать DOCK_TAB_SPLIT_TUNNEL — Split Tunneling должен быть в экспертном режиме",
        )
    }

    @Test
    fun `dock uses tab_tunneling`() {
        val expertBody = extractFunBody(source, "expertDockTabs")
        assertTrue(
            expertBody.contains("R.string.tab_tunneling") &&
                !expertBody.contains("R.string.tab_split_tunnel"),
            "expertDockTabs должен использовать отдельный tab_tunneling label.",
        )
    }

    @Test
    fun `tab_tunneling resources exist for baseline locales`() {
        val repoRoot = locateRepoRoot()
        val expected = mapOf(
            "values/strings.xml" to "Туннелирование",
            "values-en/strings.xml" to "Tunneling",
            "values-es/strings.xml" to "Túnel",
            "values-pt/strings.xml" to "Túnel",
        )
        expected.forEach { (path, label) ->
            val file = File(repoRoot, "app/src/main/res/$path")
            assertTrue(file.isFile, "strings.xml не найден: ${file.absolutePath}")
            assertTrue(
                file.readText().contains("""<string name="tab_tunneling">$label</string>"""),
                "tab_tunneling должен быть '$label' в $path",
            )
        }
    }

    @Test
    fun `ExpertMainContent использует expertDockTabs а не simpleDockTabs`() {
        for (layout in listOf("ExpertMainContent", "CompactExpertMainContent")) {
            val body = extractFunBody(source, layout)
            assertTrue(body.contains("expertDockTabs()"), "$layout обязан использовать полный набор вкладок")
            assertTrue(body.contains("DOCK_TAB_SERVERS") && body.contains("DOCK_TAB_SPLIT_TUNNEL"))
            assertFalse(body.contains("simpleDockTabs()"))
        }
    }

    private fun extractFunBody(source: String, funName: String): String {
        val pattern = Regex("""fun\s+$funName\s*\(""")
        val match = pattern.find(source) ?: error("$funName не найдена в MainScreen.kt")
        val start = match.range.first
        var depth = 0
        val bodyStart = if (funName == "MainScreen") source.indexOf("\n) {", start) else start
        var i = source.indexOf('{', bodyStart)
        val open = i
        while (i < source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open, i + 1)
                }
            }
            i++
        }
        error("закрывающая } для $funName не найдена")
    }

    private fun locateMainScreen(): File {
        val repoRoot = locateRepoRoot()
        val file = File(repoRoot, "app/src/main/java/ru/ozero/app/ui/MainScreen.kt")
        check(file.isFile) { "MainScreen.kt не найден: ${file.absolutePath}" }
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
}

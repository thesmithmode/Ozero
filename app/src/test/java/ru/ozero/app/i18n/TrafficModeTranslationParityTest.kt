package ru.ozero.app.i18n

import java.io.File
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import ru.ozero.app.ui.settings.LocaleApplier

class TrafficModeTranslationParityTest {
    private val root = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .first { File(it, "settings.gradle.kts").isFile }
    private val qualifiers = mapOf(
        "ru" to "values-ru", "en" to "values-en", "zh-CN" to "values-zh-rCN",
        "es" to "values-es", "ar" to "values-ar", "fr" to "values-fr", "hi" to "values-hi",
        "pt" to "values-pt", "de" to "values-de", "ja" to "values-ja",
    )

    @Test
    fun `language inventory includes every selectable Android and desktop language`() {
        assertEquals(qualifiers.keys, LocaleApplier.SUPPORTED_TAGS.filter { it.isNotBlank() }.toSet())
        val desktop = File(root, "desktop/src/main/kotlin/ru/ozero/desktop/settings/DesktopStrings.kt").readText()
        val declaration = desktop.lineSequence().first { "val SUPPORTED_TAGS:" in it }
        val tags = Regex("\"([^\"]*)\"").findAll(declaration)
            .map { it.groupValues[1] }.filter { it.isNotBlank() }.toSet()
        assertEquals(qualifiers.keys, tags)
    }

    @Test
    fun `every bundled string file has complete translations with compatible arguments`() {
        val directory = File(root, "app/src/main/res/values")
        val files = directory.listFiles { file -> file.name.startsWith("strings") && file.extension == "xml" }!!
        assertTrue(files.isNotEmpty(), "No default string resources found")
        val defaults = files.associate { it.name to strings("values", it.name) }
        val baseline = defaults.values.flatMap { it.entries }.associate { it.toPair() }
        assertTrue(baseline.size >= 100, "Default string resources are unexpectedly empty")
        assertTrue(baseline.values.all { it.isNotBlank() }, "Empty default translation")
        qualifiers.forEach { (tag, qualifier) ->
            val nativeDefaults = defaults.filterKeys { (it == "strings_gfvpn.xml") == (tag == "en") }
                .takeIf { tag == "ru" || tag == "en" }.orEmpty()
                .values.flatMap { it.entries }.associate { it.toPair() }
            val localizedFiles = File(root, "app/src/main/res/$qualifier")
                .listFiles { file -> file.name.startsWith("strings") && file.extension == "xml" }!!
            val actual = nativeDefaults + localizedFiles.flatMap { strings(qualifier, it.name).entries }
                .associate { it.toPair() }
            assertEquals(baseline.keys, actual.keys, "$tag has different string keys")
            assertTranslations(tag, baseline, actual)
        }
    }

    @Test
    fun `main strings exist with compatible format arguments in every selectable language`() {
        val baseline = strings("values", "strings.xml")
        assertTrue(baseline.size >= 100)
        qualifiers.filterKeys { it != "ru" }.forEach { (tag, qualifier) ->
            assertTranslations(tag, baseline, strings(qualifier, "strings.xml"))
        }
    }

    @Test
    fun `gfVPN strings exist with compatible format arguments in every selectable language`() {
        val baseline = strings("values", "strings_gfvpn.xml")
        assertTrue(baseline.size >= 30)
        qualifiers.filterKeys { it != "en" }.forEach { (tag, qualifier) ->
            assertTranslations(tag, baseline, strings(qualifier, "strings_gfvpn.xml"))
        }
    }

    @Test
    fun `process picker strings exist with compatible format arguments in every selectable language`() {
        val baseline = strings("values", "strings_desktop_process.xml")
        assertEquals(
            setOf(
                "desktop_process_search_reset", "desktop_process_selection_clear",
                "desktop_process_selected_count", "desktop_process_no_results",
            ),
            baseline.keys,
        )
        qualifiers.filterKeys { it != "ru" }.forEach { (tag, qualifier) ->
            assertTranslations(tag, baseline, strings(qualifier, "strings_desktop_process.xml"))
        }
    }

    @Test
    fun `region descriptions exist with compatible format arguments in every selectable language`() {
        val baseline = strings("values", "strings_desktop_region.xml")
        assertEquals(
            setOf(
                "routing_region_direct", "routing_region_vpn", "routing_region_default_effect",
                "routing_region_same_fallback", "routing_region_windows_effect", "routing_region_save_failed",
                "routing_region_error_group_id", "routing_region_error_rule_set_id", "routing_region_error_limit",
            ),
            baseline.keys,
        )
        qualifiers.filterKeys { it != "ru" }.forEach { (tag, qualifier) ->
            assertTranslations(tag, baseline, strings(qualifier, "strings_desktop_region.xml"))
        }
    }

    @Test
    fun `profile action accessibility label exists in every selectable language`() {
        val baseline = strings("values", "strings_desktop_profile_accessibility.xml")
        assertEquals(setOf("desktop_profile_actions"), baseline.keys)
        qualifiers.filterKeys { it != "ru" }.forEach { (tag, qualifier) ->
            assertTranslations(tag, baseline, strings(qualifier, "strings_desktop_profile_accessibility.xml"))
        }
    }

    @Test
    fun `desktop dialog strings exist with compatible format arguments in every selectable language`() {
        val baseline = strings("values", "strings_desktop_dialogs.xml")
        assertEquals(24, baseline.size)
        qualifiers.filterKeys { it != "ru" }.forEach { (tag, qualifier) ->
            assertTranslations(tag, baseline, strings(qualifier, "strings_desktop_dialogs.xml"))
        }
    }

    @Test
    fun `desktop diagnostic strings exist with compatible format arguments in every selectable language`() {
        val baseline = strings("values", "strings_desktop_diagnostics.xml")
        assertEquals(15, baseline.size)
        qualifiers.filterKeys { it != "ru" }.forEach { (tag, qualifier) ->
            assertTranslations(tag, baseline, strings(qualifier, "strings_desktop_diagnostics.xml"))
        }
    }

    private fun assertTranslations(tag: String, baseline: Map<String, String>, actual: Map<String, String>) {
        val missing = baseline.keys - actual.keys
        assertTrue(missing.isEmpty(), "$tag missing translations: $missing")
        baseline.forEach { (key, value) ->
            val translated = actual.getValue(key)
            assertTrue(translated.isNotBlank(), "$tag has an empty translation for $key")
            assertEquals(arguments(value), arguments(translated), "$tag has incompatible format arguments for $key")
        }
    }

    private fun arguments(value: String): List<String> {
        var next = 1
        var previous = 0
        return Regex("%(?:(\\d+)\\$)?([-#+ 0,(<]*)\\d*(?:\\.\\d+)?([tT]?[a-zA-Z%])")
            .findAll(value).mapNotNull { match ->
                val conversion = match.groupValues[3]
                if (conversion == "%" || conversion == "n") {
                    null
                } else {
                    val index = when {
                        '<' in match.groupValues[2] -> previous
                        match.groupValues[1].isNotEmpty() -> match.groupValues[1].toInt()
                        else -> next++
                    }
                    check(index > 0) { "Format argument has no previous index: $value" }
                    previous = index
                    "$index:$conversion"
                }
            }.sorted().toList()
    }

    private fun strings(locale: String, name: String): Map<String, String> {
        val file = File(root, "app/src/main/res/$locale/$name")
        assertTrue(file.isFile, "Missing resource file: $file")
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        val nodes = factory.newDocumentBuilder().parse(file).getElementsByTagName("string")
        return (0 until nodes.length).map { nodes.item(it) as Element }
            .filter { it.getAttribute("translatable") != "false" }
            .associate { it.getAttribute("name") to it.textContent }
    }
}

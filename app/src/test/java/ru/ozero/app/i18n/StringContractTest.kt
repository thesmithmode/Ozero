package ru.ozero.app.i18n

import java.io.File
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element

class StringContractTest {
    @Test
    fun `format arguments retain positions and types through reordering and escaped percent`() {
        assertEquals(mapOf(1 to setOf("s"), 2 to setOf("d")), stringArguments("%2\$d%% %1\$s"))
        assertEquals(mapOf(1 to setOf("d")), stringArguments("%d %<d"))
        assertEquals(mapOf(1 to setOf("f")), stringArguments("%.1f%%"))
        assertFailsWith<IllegalArgumentException> { stringArguments("%<d") }
    }

    @Test
    fun `malformed format tails fail while plain percentages remain valid`() {
        assertFailsWith<IllegalArgumentException> { stringArguments("%1\$d%") }
        assertFailsWith<IllegalArgumentException> { stringArguments("%1\$") }
        assertEquals(emptyMap(), stringArguments("Скидка 100%"))
        assertEquals(emptyMap(), stringArguments("Discount 100% complete"))
        assertEquals(mapOf(1 to setOf("d")), stringArguments("%1\$d%%"))
    }

    @Test
    fun `all supported locales preserve translatable strings and format arguments`() {
        val root = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .first { File(it, "settings.gradle.kts").isFile }
        val problems = mutableListOf<String>()
        checkResources(File(root, "app/src/main/res"), "ru", problems)
        checkResources(File(root, "engine-gfvpn/src/main/res"), "en", problems)
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    private fun checkResources(resources: File, defaultLanguage: String, problems: MutableList<String>) {
        val baseline = readStrings(File(resources, "values"))
        assertTrue(baseline.isNotEmpty(), "Default resources are missing: $resources")
        val locales = listOf("ru", "en", "zh-rCN", "es", "ar", "fr", "hi", "pt", "de", "ja")
        locales.forEach { locale ->
            val translated = if (locale == defaultLanguage) {
                val override = File(resources, "values-$locale")
                baseline + if (override.isDirectory) readStrings(override) else emptyMap()
            } else {
                readStrings(File(resources, "values-$locale"))
            }
            val required = baseline.filterValues { it.translatable }
            val missing = required.keys - translated.keys
            missing.sorted().forEach { problems += "$locale/$it is missing" }
            required.forEach resource@{ (key, source) ->
                val value = translated[key] ?: return@resource
                if (value.text.isBlank()) problems += "$locale/$key is blank"
                if (source.formatted != value.formatted) problems += "$locale/$key formatted differs"
                if (source.formatted && stringArguments(source.text) != stringArguments(value.text)) {
                    problems += "$locale/$key arguments differ: " +
                        "${stringArguments(source.text)} / ${stringArguments(value.text)}"
                }
            }
        }
    }
}

private data class ResourceString(val text: String, val translatable: Boolean, val formatted: Boolean)

private fun readStrings(directory: File): Map<String, ResourceString> {
    val factory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }
    val result = mutableMapOf<String, ResourceString>()
    val files = requireNotNull(directory.listFiles { file -> file.extension == "xml" }) { "Missing $directory" }
    files.forEach { file ->
        val children = factory.newDocumentBuilder().parse(file).documentElement.childNodes
        for (index in 0 until children.length) {
            val element = children.item(index) as? Element ?: continue
            if (element.tagName != "string") continue
            val name = element.getAttribute("name")
            val value = ResourceString(
                element.textContent,
                element.getAttribute("translatable") != "false",
                element.getAttribute("formatted") != "false",
            )
            check(result.put(name, value) == null) { "Duplicate string $directory/$name" }
        }
    }
    return result
}

private val formatSpecifier = Regex("%(?:(\\d+)\\$)?([-#+ 0,(<]*)(?:\\d+)?(?:\\.\\d+)?([tT]?[a-zA-Z%])")

internal fun stringArguments(text: String): Map<Int, Set<String>> {
    var next = 1
    var previous: Int? = null
    val arguments = mutableMapOf<Int, MutableSet<String>>()
    val matches = formatSpecifier.findAll(text).filterNot { match ->
        text.getOrNull(match.range.first - 1)?.isDigit() == true &&
            text.getOrNull(match.range.first + 1)?.isWhitespace() == true
    }.toList()
    matches.forEach { match ->
        val conversion = match.groupValues[3]
        if (conversion == "%" || conversion == "n") return@forEach
        val index = when {
            '<' in match.groupValues[2] -> requireNotNull(previous) { "Missing previous format argument" }
            match.groupValues[1].isNotEmpty() -> match.groupValues[1].toInt()
            else -> next++
        }
        previous = index
        arguments.getOrPut(index) { mutableSetOf() }.add(conversion.lowercase())
    }
    var cursor = 0
    val unparsed = matches.map { match ->
        text.substring(cursor, match.range.first).also { cursor = match.range.last + 1 }
    } + text.substring(cursor)
    unparsed.forEach { fragment ->
        require(if (arguments.isNotEmpty()) '%' !in fragment else !Regex("%\\d+\\$").containsMatchIn(fragment)) {
            "Incomplete format specifier: $text"
        }
    }
    return arguments
}

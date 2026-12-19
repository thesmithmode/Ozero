package ru.ozero.desktop.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * Android string resources (app/src/main/res/values*\/strings*.xml) shipped with the desktop build,
 * so both apps show the same texts in the same eleven UI languages.
 */
internal object DesktopStrings {
    /** Same list and order as Android LocaleApplier.SUPPORTED_TAGS; an empty tag means the system language. */
    val SUPPORTED_TAGS: List<String> = listOf("", "ru", "en", "zh-CN", "es", "ar", "fr", "hi", "pt", "de", "ja")

    private val languageAliases = mapOf("zh" to "zh-CN", "in" to "id", "id" to "id")

    private const val RESOURCE_ROOT = "ozero-android-strings"
    private const val DEFAULT_QUALIFIER = "values"
    private val cache = ConcurrentHashMap<String, Map<String, String>>()
    private val index: List<String> by lazy {
        resourceText("$RESOURCE_ROOT/index.txt").lines().map(String::trim).filter(String::isNotEmpty)
    }

    /** Resolves the stored preference (null or blank = system) to a concrete supported language tag. */
    fun resolveTag(
        preferenceTag: String?,
        systemLocale: Locale = Locale.getDefault(Locale.Category.DISPLAY),
    ): String {
        val requested = preferenceTag?.takeIf { it.isNotBlank() } ?: systemLocale.toLanguageTag()
        val locale = Locale.forLanguageTag(requested)
        val language = locale.language.lowercase(Locale.ROOT)
        return languageAliases[language] ?: language.takeIf { it.isNotEmpty() && it in SUPPORTED_TAGS } ?: "ru"
    }

    fun get(name: String, languageTag: String, vararg args: Any): String {
        val raw = qualifiers(languageTag).firstNotNullOfOrNull { table(it)[name] }
            ?: error("Android string resource is missing: $name")
        return if (args.isEmpty()) raw else String.format(Locale.forLanguageTag(languageTag), raw, *args)
    }

    fun has(name: String): Boolean = table(DEFAULT_QUALIFIER).containsKey(name)

    private fun qualifiers(languageTag: String): List<String> {
        val specific = when (languageTag) {
            "zh-CN" -> "values-zh-rCN"
            "id" -> "values-in"
            else -> "values-$languageTag"
        }
        return listOf(specific, DEFAULT_QUALIFIER)
    }

    private fun table(qualifier: String): Map<String, String> = cache.getOrPut(qualifier) {
        index.filter { it.substringBefore('/') == qualifier }
            .flatMap { parse(resourceText("$RESOURCE_ROOT/$it")).entries }
            .associate { it.key to it.value }
    }

    private fun resourceText(path: String): String =
        requireNotNull(DesktopStrings::class.java.classLoader.getResourceAsStream(path)) {
            "Bundled Android string resources are missing: $path"
        }.use { it.readBytes().decodeToString() }

    internal fun parse(xml: String): Map<String, String> {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        val document = factory.newDocumentBuilder().parse(xml.byteInputStream())
        val nodes = document.documentElement.getElementsByTagName("string")
        return (0 until nodes.length).associate { position ->
            val element = nodes.item(position) as Element
            element.getAttribute("name") to unescape(element.textContent)
        }
    }

    /** Android resource string rules: optional surrounding quotes, backslash escapes, collapsed whitespace. */
    internal fun unescape(value: String): String {
        val result = StringBuilder()
        var quoted = false
        var pendingSpace = false
        var index = 0
        fun append(char: Char) {
            if (pendingSpace && result.isNotEmpty()) result.append(' ')
            pendingSpace = false
            result.append(char)
        }
        while (index < value.length) {
            val char = value[index]
            when {
                char == '\\' && index + 1 < value.length -> {
                    index++
                    append(
                        when (val escaped = value[index]) {
                            'n' -> '\n'
                            't' -> '\t'
                            else -> escaped
                        },
                    )
                }
                char == '"' -> quoted = !quoted
                char.isWhitespace() && !quoted -> pendingSpace = true
                else -> append(char)
            }
            index++
        }
        return result.toString()
    }
}

/** Resolved UI language tag (see [DesktopStrings.resolveTag]); Russian matches Android's default resources. */
internal val LocalDesktopLanguageTag = staticCompositionLocalOf { "ru" }

@Composable
@ReadOnlyComposable
internal fun desktopString(name: String, vararg args: Any): String =
    DesktopStrings.get(name, LocalDesktopLanguageTag.current, *args)

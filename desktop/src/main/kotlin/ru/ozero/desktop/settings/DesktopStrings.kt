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
        desktopLabels[name]?.let { return it[languageTag] ?: it.getValue("en") }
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

private val desktopLabelLanguages = listOf("ru", "en", "zh-CN", "es", "ar", "fr", "hi", "pt", "de", "ja")

private val desktopLabels = mapOf(
    "desktop_settings_separate" to "Для этого раздела доступен отдельный экран настроек.|This section has a separate settings screen.|此部分有独立的设置页面。|Esta sección tiene una pantalla de ajustes independiente.|لهذا القسم شاشة إعدادات منفصلة.|Cette section dispose d’un écran de réglages distinct.|इस अनुभाग की अलग सेटिंग स्क्रीन है।|Esta seção tem uma tela de configurações separada.|Dieser Bereich hat einen eigenen Einstellungsbildschirm.|このセクションには専用の設定画面があります。".split("|").let { desktopLabelLanguages.zip(it).toMap() },
    "desktop_proxy_unavailable" to "В ПК-версии пока доступен только режим TUN: движки запускаются за системным TUN, отдельный локальный SOCKS5 для ручной настройки приложений ещё не реализован.|Only TUN mode is currently available on desktop. Engines run behind the system TUN; a separate local SOCKS5 proxy for manually configuring applications is not yet available.|桌面版目前仅支持 TUN 模式。引擎通过系统 TUN 运行，供应用手动配置的独立本地 SOCKS5 代理尚未实现。|Por ahora solo está disponible el modo TUN en escritorio. Los motores funcionan tras el TUN del sistema y aún no hay un proxy SOCKS5 local independiente para configurar aplicaciones manualmente.|يتوفر وضع TUN فقط حاليًا على سطح المكتب. تعمل المحركات عبر TUN النظام، ولم يتوفر بعد وكيل SOCKS5 محلي مستقل لإعداد التطبيقات يدويًا.|Seul le mode TUN est actuellement disponible sur ordinateur. Les moteurs passent par le TUN système et aucun proxy SOCKS5 local distinct ne permet encore de configurer les applications manuellement.|डेस्कटॉप पर अभी केवल TUN मोड उपलब्ध है। इंजन सिस्टम TUN के माध्यम से चलते हैं। ऐप को मैन्युअल रूप से कॉन्फ़िगर करने के लिए अलग स्थानीय SOCKS5 अभी उपलब्ध नहीं है।|No desktop, apenas o modo TUN está disponível. Os motores usam o TUN do sistema e ainda não há um proxy SOCKS5 local separado para configurar aplicativos manualmente.|Auf dem Desktop ist derzeit nur der TUN-Modus verfügbar. Die Module laufen über das System-TUN. Ein separater lokaler SOCKS5-Proxy zur manuellen App-Konfiguration fehlt noch.|デスクトップでは現在 TUN モードのみ利用できます。エンジンはシステム TUN を使用します。アプリの手動設定用の独立したローカル SOCKS5 は未実装です。".split("|").let { desktopLabelLanguages.zip(it).toMap() },
    "desktop_traffic_unavailable" to "Счётчики трафика недоступны|Traffic counters unavailable|流量计数器不可用|Contadores de tráfico no disponibles|عدادات حركة البيانات غير متاحة|Compteurs de trafic indisponibles|ट्रैफ़िक काउंटर उपलब्ध नहीं हैं|Contadores de tráfego indisponíveis|Verkehrszähler nicht verfügbar|通信量カウンターを利用できません".split("|").let { desktopLabelLanguages.zip(it).toMap() },
    "desktop_ip_unknown" to "IP не определён|IP unknown|IP 未知|IP desconocida|عنوان IP غير معروف|IP inconnue|IP अज्ञात है|IP desconhecido|IP unbekannt|IP 不明".split("|").let { desktopLabelLanguages.zip(it).toMap() },
    "desktop_switch_engine" to "Переключить движок|Switch engine|切换引擎|Cambiar motor|تبديل المحرك|Changer de moteur|इंजन बदलें|Trocar motor|Modul wechseln|エンジンを切り替える".split("|").let { desktopLabelLanguages.zip(it).toMap() },
    "desktop_open_engine_settings" to "Открыть настройки движка|Open engine settings|打开引擎设置|Abrir ajustes del motor|فتح إعدادات المحرك|Ouvrir les réglages du moteur|इंजन की सेटिंग खोलें|Abrir configurações do motor|Moduleinstellungen öffnen|エンジン設定を開く".split("|").let { desktopLabelLanguages.zip(it).toMap() },
    "desktop_engine_settings" to "Параметры движка|Engine settings|引擎设置|Ajustes del motor|إعدادات المحرك|Réglages du moteur|इंजन की सेटिंग|Configurações do motor|Moduleinstellungen|エンジン設定".split("|").let { desktopLabelLanguages.zip(it).toMap() },
    "desktop_error_message" to "Сообщение об ошибке|Error message|错误消息|Mensaje de error|رسالة خطأ|Message d’erreur|त्रुटि संदेश|Mensagem de erro|Fehlermeldung|エラーメッセージ".split("|").let { desktopLabelLanguages.zip(it).toMap() },
    "desktop_details" to "Подробнее|Details|详情|Detalles|التفاصيل|Détails|विवरण|Detalhes|Details|詳細".split("|").let { desktopLabelLanguages.zip(it).toMap() },
    "desktop_hide" to "Скрыть|Hide|隐藏|Ocultar|إخفاء|Masquer|छिपाएँ|Ocultar|Ausblenden|非表示".split("|").let { desktopLabelLanguages.zip(it).toMap() },
    "desktop_cancel_connect" to "Отменить подключение|Cancel connection|取消连接|Cancelar conexión|إلغاء الاتصال|Annuler la connexion|कनेक्शन रद्द करें|Cancelar conexão|Verbindung abbrechen|接続をキャンセル".split("|").let { desktopLabelLanguages.zip(it).toMap() },
    "desktop_stop_byedpi" to "Остановить ByeDPI|Stop ByeDPI|停止 ByeDPI|Detener ByeDPI|إيقاف ByeDPI|Arrêter ByeDPI|ByeDPI रोकें|Parar ByeDPI|ByeDPI stoppen|ByeDPI を停止".split("|").let { desktopLabelLanguages.zip(it).toMap() },
)

/** Resolved UI language tag (see [DesktopStrings.resolveTag]); Russian matches Android's default resources. */
internal val LocalDesktopLanguageTag = staticCompositionLocalOf { "ru" }

@Composable
@ReadOnlyComposable
internal fun desktopString(name: String, vararg args: Any): String =
    DesktopStrings.get(name, LocalDesktopLanguageTag.current, *args)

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
        desktopLabels[name]?.let {
            val value = it[languageTag] ?: it.getValue("en")
            return if (args.isEmpty()) value else String.format(Locale.forLanguageTag(languageTag), value, *args)
        }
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

private val desktopLabels: Map<String, Map<String, String>> = """
desktop_servers_heading|Серверы|Servers|服务器|Servidores|الخوادم|Serveurs|सर्वर|Servidores|Server|サーバー
desktop_tray_show|Показать Ozero|Show Ozero|显示 Ozero|Mostrar Ozero|إظهار Ozero|Afficher Ozero|Ozero दिखाएँ|Mostrar Ozero|Ozero anzeigen|Ozero を表示
desktop_tray_quit|Выход|Quit|退出|Salir|خروج|Quitter|बाहर निकलें|Sair|Beenden|終了
desktop_tray_wait|Подождите…|Please wait…|请稍候…|Espera…|انتظر…|Patientez…|कृपया प्रतीक्षा करें…|Aguarde…|Bitte warten…|お待ちください…
desktop_tray_active|Активный сеанс|Session active|会话进行中|Sesión activa|جلسة نشطة|Session active|सत्र सक्रिय है|Sessão ativa|Sitzung aktiv|セッション実行中
desktop_tray_busy|Выполняется операция|Operation in progress|操作进行中|Operación en curso|العملية جارية|Opération en cours|कार्य जारी है|Operação em andamento|Vorgang läuft|処理中
desktop_tray_unavailable|Недоступно|Unavailable|不可用|No disponible|غير متاح|Indisponible|उपलब्ध नहीं|Indisponível|Nicht verfügbar|利用不可
desktop_process_pick|Выбрать из запущенных процессов|Choose from running processes|从运行中的进程选择|Elegir entre los procesos activos|اختر من العمليات الجارية|Choisir parmi les processus actifs|चल रही प्रक्रियाओं से चुनें|Escolher entre processos em execução|Aus laufenden Prozessen auswählen|実行中のプロセスから選択
desktop_process_hide|Скрыть список процессов|Hide process list|隐藏进程列表|Ocultar la lista de procesos|إخفاء قائمة العمليات|Masquer la liste des processus|प्रक्रिया सूची छिपाएँ|Ocultar lista de processos|Prozessliste ausblenden|プロセス一覧を閉じる
desktop_process_search|Поиск процесса|Search processes|搜索进程|Buscar procesos|البحث عن عملية|Rechercher un processus|प्रक्रियाएँ खोजें|Buscar processos|Prozesse suchen|プロセスを検索
desktop_process_load_failed|Не удалось прочитать список. Закройте и откройте его ещё раз.|Could not read the list. Close and reopen it to retry.|无法读取列表。请关闭后重试。|No se pudo leer la lista. Ciérrala y ábrela de nuevo.|تعذرت قراءة القائمة. أغلقها وافتحها مجددًا.|Impossible de lire la liste. Fermez-la, puis rouvrez-la.|सूची नहीं पढ़ी जा सकी। दोबारा खोलकर देखें।|Não foi possível ler a lista. Feche e abra novamente.|Liste nicht lesbar. Zum Wiederholen schließen und erneut öffnen.|一覧を読み込めませんでした。閉じて開き直してください。
desktop_onboarding_permissions|Для настройки VPN нужны системные права. Ozero использует установленную сетевую службу или системный помощник. Запускайте приложение от обычного пользователя.|Ozero uses an installed network service or system helper to configure the VPN. Run the app as your normal user, not as an administrator.|Ozero 使用已安装的网络服务或系统辅助程序配置 VPN。请使用普通用户身份运行应用。|Ozero usa un servicio de red instalado o un asistente del sistema para configurar la VPN. Abre la aplicación como usuario normal, no como administrador.|يستخدم Ozero خدمة شبكة مثبتة أو أداة مساعدة للنظام لإعداد اتصال VPN. شغّل التطبيق بحساب مستخدم عادي وليس كمسؤول.|Ozero configure le VPN à l’aide du service réseau installé ou d’un outil système. Lancez l’application avec votre compte habituel, sans droits d’administration.|Ozero VPN सेट अप करने के लिए स्थापित नेटवर्क सेवा या सिस्टम सहायक का उपयोग करता है। ऐप को सामान्य उपयोगकर्ता के रूप में चलाएँ, व्यवस्थापक के रूप में नहीं।|O Ozero usa um serviço de rede instalado ou um auxiliar do sistema para configurar a VPN. Abra o aplicativo como usuário comum, não como administrador.|Ozero richtet das VPN über einen installierten Netzwerkdienst oder ein Systemhilfsprogramm ein. Starte die App als normaler Benutzer, nicht als Administrator.|Ozero はインストール済みのネットワークサービスまたはシステムヘルパーを使って VPN を設定します。アプリは管理者ではなく一般ユーザーとして起動してください。
desktop_onboarding_save_failed|Не удалось сохранить настройки. Проверьте доступ к настройкам и повторите попытку.|Could not save your settings. Check that you can write to the settings folder, then try again.|无法保存设置。请检查设置文件夹的写入权限，然后重试。|No se han guardado los ajustes. Comprueba que puedes escribir en la carpeta de ajustes y vuelve a intentarlo.|تعذّر حفظ الإعدادات. تأكّد من إمكانية الكتابة في مجلد الإعدادات ثم أعد المحاولة.|Impossible d’enregistrer les paramètres. Vérifiez vos droits d’écriture sur le dossier des paramètres, puis réessayez.|सेटिंग्स सेव नहीं हो सकीं। सेटिंग्स फ़ोल्डर में लिखने की अनुमति जाँचें और फिर से कोशिश करें।|Não foi possível salvar as configurações. Verifique se você pode gravar na pasta de configurações e tente novamente.|Die Einstellungen konnten nicht gespeichert werden. Prüfe die Schreibrechte für den Einstellungsordner und versuche es erneut.|設定を保存できませんでした。設定フォルダーへの書き込み権限を確認して、もう一度お試しください。
desktop_recheck_warp_service|Проверить снова|Check again|重新检查|Volver a comprobar|تحقق مجددًا|Vérifier à nouveau|फिर से जाँचें|Verificar novamente|Erneut prüfen|もう一度確認
desktop_settings_separate|Для этого раздела доступен отдельный экран настроек.|This section has a separate settings screen.|此部分有独立的设置页面。|Esta sección tiene una pantalla de ajustes independiente.|لهذا القسم شاشة إعدادات منفصلة.|Cette section dispose d’un écran de réglages distinct.|इस अनुभाग की अलग सेटिंग स्क्रीन है।|Esta seção tem uma tela de configurações separada.|Dieser Bereich hat einen eigenen Einstellungsbildschirm.|このセクションには専用の設定画面があります。
desktop_proxy_unavailable|В ПК-версии пока доступен только режим TUN: движки запускаются за системным TUN, отдельный локальный SOCKS5 для ручной настройки приложений ещё не реализован.|Only TUN mode is currently available on desktop. Engines run behind the system TUN; a separate local SOCKS5 proxy for manually configuring applications is not yet available.|桌面版目前仅支持 TUN 模式。引擎通过系统 TUN 运行，供应用手动配置的独立本地 SOCKS5 代理尚未实现。|Por ahora solo está disponible el modo TUN en escritorio. Los motores funcionan tras el TUN del sistema y aún no hay un proxy SOCKS5 local independiente para configurar aplicaciones manualmente.|يتوفر وضع TUN فقط حاليًا على سطح المكتب. تعمل المحركات عبر TUN النظام، ولم يتوفر بعد وكيل SOCKS5 محلي مستقل لإعداد التطبيقات يدويًا.|Seul le mode TUN est actuellement disponible sur ordinateur. Les moteurs passent par le TUN système et aucun proxy SOCKS5 local distinct ne permet encore de configurer les applications manuellement.|डेस्कटॉप पर अभी केवल TUN मोड उपलब्ध है। इंजन सिस्टम TUN के माध्यम से चलते हैं। ऐप को मैन्युअल रूप से कॉन्फ़िगर करने के लिए अलग स्थानीय SOCKS5 अभी उपलब्ध नहीं है।|No desktop, apenas o modo TUN está disponível. Os motores usam o TUN do sistema e ainda não há um proxy SOCKS5 local separado para configurar aplicativos manualmente.|Auf dem Desktop ist derzeit nur der TUN-Modus verfügbar. Die Module laufen über das System-TUN. Ein separater lokaler SOCKS5-Proxy zur manuellen App-Konfiguration fehlt noch.|デスクトップでは現在 TUN モードのみ利用できます。エンジンはシステム TUN を使用します。アプリの手動設定用の独立したローカル SOCKS5 は未実装です。
desktop_traffic_unavailable|Счётчики трафика недоступны|Traffic counters unavailable|流量计数器不可用|Contadores de tráfico no disponibles|عدادات حركة البيانات غير متاحة|Compteurs de trafic indisponibles|ट्रैफ़िक काउंटर उपलब्ध नहीं हैं|Contadores de tráfego indisponíveis|Verkehrszähler nicht verfügbar|通信量カウンターを利用できません
desktop_ip_unknown|IP не определён|IP unknown|IP 未知|IP desconocida|عنوان IP غير معروف|IP inconnue|IP अज्ञात है|IP desconhecido|IP unbekannt|IP 不明
desktop_open_engine_settings|Открыть настройки движка|Open engine settings|打开引擎设置|Abrir ajustes del motor|فتح إعدادات المحرك|Ouvrir les réglages du moteur|इंजन की सेटिंग खोलें|Abrir configurações do motor|Moduleinstellungen öffnen|エンジン設定を開く
desktop_engine_settings|Параметры движка|Engine settings|引擎设置|Ajustes del motor|إعدادات المحرك|Réglages du moteur|इंजन की सेटिंग|Configurações do motor|Moduleinstellungen|エンジン設定
desktop_error_message|Сообщение об ошибке|Error message|错误消息|Mensaje de error|رسالة خطأ|Message d’erreur|त्रुटि संदेश|Mensagem de erro|Fehlermeldung|エラーメッセージ
desktop_details|Подробнее|Details|详情|Detalles|التفاصيل|Détails|विवरण|Detalhes|Details|詳細
desktop_hide|Скрыть|Hide|隐藏|Ocultar|إخفاء|Masquer|छिपाएँ|Ocultar|Ausblenden|非表示
desktop_status_checking|Проверка подключения…|Checking connection…|正在检查连接…|Comprobando la conexión…|جارٍ التحقق من الاتصال…|Vérification de la connexion…|कनेक्शन की जाँच हो रही है…|Verificando a conexão…|Verbindung wird geprüft…|接続を確認中…
desktop_status_local_mode|Локальный режим|Local mode|本地模式|Modo local|الوضع المحلي|Mode local|स्थानीय मोड|Modo local|Lokaler Modus|ローカルモード
desktop_status_route_active|Маршрут активен|Route active|路由已启用|Ruta activa|المسار نشط|Route active|मार्ग सक्रिय है|Rota ativa|Route aktiv|ルートは有効です
desktop_cancel_connect|Отменить подключение|Cancel connection|取消连接|Cancelar conexión|إلغاء الاتصال|Annuler la connexion|कनेक्शन रद्द करें|Cancelar conexão|Verbindung abbrechen|接続をキャンセル
desktop_stop_byedpi|Остановить ByeDPI|Stop ByeDPI|停止 ByeDPI|Detener ByeDPI|إيقاف ByeDPI|Arrêter ByeDPI|ByeDPI रोकें|Parar ByeDPI|ByeDPI stoppen|ByeDPI を停止
desktop_route_title|Маршрутизация|Routing|路由|Enrutamiento|التوجيه|Routage|रूटिंग|Roteamento|Routing|ルーティング
desktop_route_default|Маршрут по умолчанию|Default route|默认路由|Ruta predeterminada|المسار الافتراضي|Route par défaut|डिफ़ॉल्ट मार्ग|Rota padrão|Standardroute|既定のルート
desktop_route_groups|Группы|Groups|组|Grupos|المجموعات|Groupes|समूह|Grupos|Gruppen|グループ
desktop_route_private|Приватные сети напрямую|Private networks directly|私有网络直连|Redes privadas directas|الشبكات الخاصة مباشرة|Réseaux privés en direct|निजी नेटवर्क सीधे|Redes privadas diretamente|Private Netze direkt|プライベートネットワークを直接接続
desktop_route_russia|Пресет «Россия»|Russia preset|俄罗斯预设|Preajuste Rusia|إعداد روسيا المسبق|Préréglage Russie|रूस प्रीसेट|Predefinição Rússia|Russland-Voreinstellung|ロシアのプリセット
desktop_route_full|Всё через VPN|All through VPN|全部通过 VPN|Todo por VPN|الكل عبر VPN|Tout via VPN|सब VPN से|Tudo pela VPN|Alles über VPN|すべて VPN 経由
desktop_route_auto|Текущий движок|Current engine|当前引擎|Motor actual|المحرك الحالي|Moteur actuel|वर्तमान इंजन|Motor atual|Aktuelles Modul|現在のエンジン
desktop_route_engine|Движок|Engine|引擎|Motor|المحرك|Moteur|इंजन|Motor|Modul|エンジン
desktop_route_direct|Напрямую|Direct|直连|Directo|مباشر|Direct|सीधा|Direto|Direkt|直接
desktop_route_block|Блокировать|Block|阻止|Bloquear|حظر|Bloquer|ब्लॉक करें|Bloquear|Blockieren|ブロック
desktop_route_priority|Приоритет %s|Priority %s|优先级 %s|Prioridad %s|الأولوية %s|Priorité %s|प्राथमिकता %s|Prioridade %s|Priorität %s|優先度 %s
desktop_route_add|Добавить группу|Add group|添加组|Añadir grupo|إضافة مجموعة|Ajouter un groupe|समूह जोड़ें|Adicionar grupo|Gruppe hinzufügen|グループを追加
desktop_route_group|Группа|Group|组|Grupo|مجموعة|Groupe|समूह|Grupo|Gruppe|グループ
desktop_route_name|Название|Name|名称|Nombre|الاسم|Nom|नाम|Nome|Name|名前
desktop_route_action|Действие|Action|操作|Acción|الإجراء|Action|कार्रवाई|Ação|Aktion|操作
desktop_route_edit|Изменить|Edit|编辑|Editar|تعديل|Modifier|बदलें|Editar|Bearbeiten|編集
desktop_route_delete|Удалить|Delete|删除|Eliminar|حذف|Supprimer|हटाएँ|Excluir|Löschen|削除
desktop_route_all_hint|Правила действуют для всех приложений. Если совпадений нет, используется маршрут по умолчанию.|Rules apply to all applications. Unmatched traffic uses the default route.|规则适用于所有应用。未匹配的流量使用默认路由。|Las reglas se aplican a todas las aplicaciones. El tráfico sin coincidencias usa la ruta predeterminada.|تنطبق القواعد على جميع التطبيقات. تستخدم الحركة غير المطابقة المسار الافتراضي.|Les règles concernent toutes les applications. Le trafic sans correspondance suit la route par défaut.|नियम सभी ऐप पर लागू होते हैं। बिना मिलान का ट्रैफ़िक डिफ़ॉल्ट मार्ग लेता है।|As regras valem para todos os aplicativos. O tráfego sem correspondência usa a rota padrão.|Regeln gelten für alle Anwendungen. Ohne Treffer gilt die Standardroute.|ルールはすべてのアプリに適用されます。一致しない通信は既定のルートを使用します。
desktop_route_lan_hint|Локальные и специальные адреса обходят туннель. Для остальных действуют правила и маршрут по умолчанию.|Local and special addresses bypass the tunnel. Other traffic follows the rules and default route.|本地和特殊地址绕过隧道。其他流量遵循规则和默认路由。|Las direcciones locales y especiales evitan el túnel. El resto sigue las reglas y la ruta predeterminada.|تتجاوز العناوين المحلية والخاصة النفق. تتبع الحركة الأخرى القواعد والمسار الافتراضي.|Les adresses locales et spéciales contournent le tunnel. Le reste suit les règles et la route par défaut.|स्थानीय और विशेष पते टनल से बाहर जाते हैं। बाकी ट्रैफ़िक नियम और डिफ़ॉल्ट मार्ग का पालन करता है।|Endereços locais e especiais ignoram o túnel. O restante segue as regras e a rota padrão.|Lokale und spezielle Adressen umgehen den Tunnel. Sonst gelten Regeln und Standardroute.|ローカルおよび特殊なアドレスはトンネルを経由しません。他の通信にはルールと既定のルートが適用されます。
desktop_route_lan_conflict|Обход локальной сети несовместим с запретом прямого доступа к ней.|LAN bypass conflicts with disabling direct access to private networks.|局域网绕过与禁止直接访问私有网络的设置冲突。|La exclusión de la red local es incompatible con desactivar el acceso directo a redes privadas.|يتعارض تجاوز الشبكة المحلية مع تعطيل الوصول المباشر إلى الشبكات الخاصة.|Le contournement du réseau local est incompatible avec la désactivation de l’accès direct aux réseaux privés.|स्थानीय नेटवर्क को बायपास करना निजी नेटवर्क तक सीधी पहुँच बंद करने के साथ असंगत है।|Ignorar a rede local é incompatível com desativar o acesso direto a redes privadas.|Die LAN-Umgehung ist mit deaktiviertem Direktzugriff auf private Netze unvereinbar.|LAN バイパスはプライベートネットワークへの直接アクセスを無効にする設定と併用できません。
desktop_bye_strategy_note|Тест запускает отдельный локальный SOCKS5 при выключенном VPN, без фильтра hosts. Проверяется HTTPS-ответ и ограниченный фрагмент данных по IPv4. «Применить» меняет только аргументы ByeDPI.|Tests a separate local SOCKS5 listener with VPN off, without host filters. It checks an HTTPS response and a bounded data sample over IPv4. Apply changes only ByeDPI arguments.|关闭 VPN 后使用独立本地 SOCKS5 测试，不使用主机过滤器。通过 IPv4 检查 HTTPS 响应和有限的数据样本。应用仅更改 ByeDPI 参数。|Prueba un SOCKS5 local independiente con la VPN desactivada, sin filtros de hosts. Comprueba la respuesta HTTPS y una muestra limitada de datos por IPv4. Aplicar solo cambia los argumentos de ByeDPI.|يختبر SOCKS5 محليًا مستقلًا مع إيقاف VPN ودون تصفية المضيفين. يتحقق من استجابة HTTPS وعينة بيانات محدودة عبر IPv4. التطبيق يغيّر وسائط ByeDPI فقط.|Teste un SOCKS5 local séparé, VPN désactivé, sans filtre d’hôtes. Vérifie la réponse HTTPS et un échantillon de données limité via IPv4. Appliquer ne modifie que les arguments ByeDPI.|VPN बंद होने पर अलग स्थानीय SOCKS5 और बिना होस्ट फ़िल्टर के परीक्षण करता है। IPv4 पर HTTPS उत्तर और सीमित डेटा नमूना जाँचता है। लागू करने से केवल ByeDPI तर्क बदलते हैं।|Testa um SOCKS5 local separado com a VPN desligada, sem filtros de hosts. Verifica a resposta HTTPS e uma amostra limitada de dados por IPv4. Aplicar altera apenas os argumentos do ByeDPI.|Testet einen separaten lokalen SOCKS5 bei deaktiviertem VPN ohne Hostfilter. Prüft HTTPS-Antwort und begrenzte Datenprobe über IPv4. Anwenden ändert nur die ByeDPI-Argumente.|VPN をオフにしてホストフィルターなしのローカル SOCKS5 をテストします。IPv4 で HTTPS 応答と限定されたデータサンプルを確認します。適用は ByeDPI の引数のみ変更します。
desktop_bye_strategy_cleanup|Очистка тестового ByeDPI не завершена. Повторите остановку.|Test ByeDPI cleanup is incomplete. Retry Stop.|测试 ByeDPI 尚未完全清理。请重试停止。|La limpieza de ByeDPI no se completó. Vuelva a detenerlo.|لم يكتمل تنظيف ByeDPI التجريبي. أعد محاولة الإيقاف.|Le nettoyage du ByeDPI de test est incomplet. Réessayez d’arrêter.|परीक्षण ByeDPI की सफ़ाई अधूरी है। फिर रोकने का प्रयास करें।|A limpeza do ByeDPI de teste está incompleta. Tente parar novamente.|Der Test-ByeDPI wurde nicht vollständig beendet. Erneut stoppen.|テスト用 ByeDPI の終了が完了していません。停止を再試行してください。
desktop_bye_strategy_unsupported|Не поддерживается в этой версии|Unsupported by this build|此版本不支持|No compatible con esta versión|غير مدعوم في هذا الإصدار|Non pris en charge par cette version|इस बिल्ड में असमर्थित|Não suportado por esta versão|Von diesem Build nicht unterstützt|このビルドでは未対応
desktop_bye_strategy_start_failed|Не удалось запустить|Could not start|无法启动|No se pudo iniciar|تعذر بدء التشغيل|Impossible de démarrer|प्रारंभ नहीं हो सका|Não foi possível iniciar|Start fehlgeschlagen|起動できませんでした
desktop_bye_strategy_score|Доступно: %1${'$'}d из %2${'$'}d|Reachable: %1${'$'}d of %2${'$'}d|可访问：%1${'$'}d / %2${'$'}d|Accesibles: %1${'$'}d de %2${'$'}d|يمكن الوصول إلى %1${'$'}d من %2${'$'}d|Accessibles : %1${'$'}d sur %2${'$'}d|पहुँच योग्य: %2${'$'}d में से %1${'$'}d|Acessíveis: %1${'$'}d de %2${'$'}d|Erreichbar: %1${'$'}d von %2${'$'}d|到達可能: %1${'$'}d / %2${'$'}d
desktop_bye_strategy_hide|Скрыть детали|Hide details|隐藏详情|Ocultar detalles|إخفاء التفاصيل|Masquer les détails|विवरण छिपाएँ|Ocultar detalhes|Details ausblenden|詳細を隠す
desktop_bye_strategy_details|Результаты по сайтам|Site results|网站结果|Resultados por sitio|نتائج المواقع|Résultats par site|साइट परिणाम|Resultados por site|Ergebnisse pro Website|サイト別の結果
desktop_route_default_hint|Трафик, который не попал ни в одну группу.|Traffic that did not match any group.|未匹配任何组的流量。|Tráfico que no coincide con ningún grupo.|حركة البيانات التي لا تطابق أي مجموعة.|Trafic ne correspondant à aucun groupe.|किसी समूह से मेल न खाने वाला ट्रैफ़िक।|Tráfego sem correspondência em grupos.|Verkehr ohne passende Gruppe.|どのグループにも一致しない通信。
desktop_route_groups_hint|Группы проверяются сверху вниз, срабатывает первая совпавшая.|Groups are checked from top to bottom. The first match applies.|从上到下检查各组，使用第一个匹配项。|Los grupos se comprueban de arriba abajo. Se aplica la primera coincidencia.|تُفحص المجموعات من الأعلى إلى الأسفل ويُطبق أول تطابق.|Les groupes sont vérifiés de haut en bas. Le premier correspondant est appliqué.|समूह ऊपर से नीचे जाँचे जाते हैं। पहला मिलान लागू होता है।|Os grupos são verificados de cima para baixo. Vale a primeira correspondência.|Gruppen werden von oben nach unten geprüft. Der erste Treffer gilt.|上から順に確認し、最初の一致を適用します。
desktop_route_empty|Групп пока нет: весь трафик идёт по маршруту по умолчанию.|No groups yet. All traffic uses the default route.|暂无组，所有流量使用默认路由。|No hay grupos. Todo el tráfico usa la ruta predeterminada.|لا توجد مجموعات بعد. تستخدم كل الحركة المسار الافتراضي.|Aucun groupe. Tout le trafic utilise la route par défaut.|अभी कोई समूह नहीं है। सारा ट्रैफ़िक डिफ़ॉल्ट मार्ग लेता है।|Nenhum grupo. Todo o tráfego usa a rota padrão.|Keine Gruppen. Der gesamte Verkehr nutzt die Standardroute.|グループはありません。すべて既定のルートを使用します。
desktop_route_apply|Сохранённые изменения правил применятся при следующем подключении.|Saved rule changes apply on the next connection.|保存的规则更改将在下次连接时生效。|Los cambios se aplicarán en la próxima conexión.|تُطبق التغييرات المحفوظة عند الاتصال التالي.|Les modifications seront appliquées à la prochaine connexion.|बदलाव अगले कनेक्शन पर लागू होंगे।|As alterações serão aplicadas na próxima conexão.|Änderungen gelten ab der nächsten Verbindung.|変更は次回の接続時に適用されます。
desktop_route_logic|Условия AND должны выполниться все, OR — любое. Значения одного типа объединяются через OR.|AND requires all conditions, OR requires any. Values of the same type are combined with OR.|AND 要求全部条件匹配，OR 要求任一条件匹配。同类型值以 OR 组合。|AND requiere todas las condiciones, OR cualquiera. Los valores del mismo tipo se combinan con OR.|يتطلب AND جميع الشروط ويتطلب OR أي شرط. تُجمع القيم من النوع نفسه باستخدام OR.|AND exige toutes les conditions, OR une seule. Les valeurs de même type sont combinées avec OR.|AND में सभी शर्तें और OR में कोई एक शर्त चाहिए। समान प्रकार के मान OR से जुड़ते हैं।|AND exige todas as condições, OR qualquer uma. Valores do mesmo tipo são combinados com OR.|AND verlangt alle Bedingungen, OR eine beliebige. Werte desselben Typs werden mit OR kombiniert.|AND は全条件、OR はいずれかの条件を必要とします。同じ種類の値は OR で結合されます。
desktop_route_linux|Linux: маршрутизация выполняется sing-box. Если правило нельзя собрать или движок не поддерживает SOCKS/Bridge, подключение завершится ошибкой.|Linux: sing-box handles routing. Connection fails if a rule cannot be built or the engine lacks SOCKS/Bridge support.|Linux 使用 sing-box 路由。无法构建规则或引擎不支持 SOCKS/Bridge 时连接失败。|Linux usa sing-box para enrutar. La conexión falla si no se puede crear una regla o falta soporte SOCKS/Bridge.|يستخدم Linux نظام sing-box للتوجيه. يفشل الاتصال إذا تعذر بناء قاعدة أو لم يدعم المحرك SOCKS/Bridge.|Linux utilise sing-box pour le routage. La connexion échoue si une règle ne peut être créée ou si SOCKS/Bridge est absent.|Linux में sing-box रूटिंग करता है। नियम न बनने या SOCKS/Bridge उपलब्ध न होने पर कनेक्शन विफल होगा।|No Linux, sing-box faz o roteamento. A conexão falha se uma regra não puder ser criada ou faltar suporte a SOCKS/Bridge.|Linux nutzt sing-box für Routing. Die Verbindung schlägt fehl, wenn eine Regel nicht erstellt werden kann oder SOCKS/Bridge fehlt.|Linux では sing-box がルーティングします。ルールを構築できない場合や SOCKS/Bridge 非対応の場合は接続に失敗します。
desktop_route_sets|списков|lists|列表|listas|قوائم|listes|सूचियाँ|listas|Listen|リスト
desktop_route_domains|доменов|domains|域名|dominios|نطاقات|domaines|डोमेन|domínios|Domains|ドメイン
desktop_route_subnets|подсетей|subnets|子网|subredes|شبكات فرعية|sous-réseaux|सबनेट|sub-redes|Subnetze|サブネット
desktop_route_ports|портов|ports|端口|puertos|منافذ|ports|पोर्ट|portas|Ports|ポート
desktop_route_processes|процессов|processes|进程|procesos|عمليات|processus|प्रक्रियाएँ|processos|Prozesse|プロセス
desktop_route_protocols|протоколов|protocols|协议|protocolos|بروتوكولات|protocoles|प्रोटोकॉल|protocolos|Protokolle|プロトコル
desktop_route_empty_source|пусто|empty|空|vacío|فارغ|vide|खाली|vazio|leer|空
desktop_dns_tun|DNS для TUN|DNS for TUN|TUN 的 DNS|DNS para TUN|DNS لـ TUN|DNS pour TUN|TUN के लिए DNS|DNS para TUN|DNS für TUN|TUN の DNS
desktop_tg_unavailable|Telegram WSS пока недоступен на ПК. Режим через WARP есть, но прямое подключение и резервный маршрут ещё не прошли полную проверку.|Telegram WSS is not selectable on desktop yet. Its WARP mode exists, but the direct connection and fallback route have not been fully verified.|桌面版暂不能选择 Telegram WSS。已有 WARP 模式，但直连与备用路由尚未完成验证。|Telegram WSS aún no se puede seleccionar en escritorio. Existe el modo WARP, pero faltan pruebas de la conexión directa y la ruta alternativa.|لا يمكن اختيار Telegram WSS على سطح المكتب بعد. وضع WARP موجود، لكن الاتصال المباشر والمسار الاحتياطي لم يُختبرا بالكامل بعد.|Telegram WSS n’est pas encore sélectionnable sur ordinateur. Le mode WARP existe, mais la connexion directe et la route de secours n’ont pas été entièrement vérifiées.|डेस्कटॉप पर अभी Telegram WSS नहीं चुन सकते। WARP मोड मौजूद है, लेकिन सीधे कनेक्शन और वैकल्पिक मार्ग का पूरा परीक्षण बाकी है।|Ainda não é possível selecionar o Telegram WSS no computador. O modo WARP existe, mas a conexão direta e a rota de contingência não foram totalmente verificadas.|Telegram WSS ist auf dem Desktop noch nicht auswählbar. Der WARP-Modus ist vorhanden, aber die Direktverbindung und die Ausweichroute sind noch nicht vollständig geprüft.|デスクトップ版では Telegram WSS をまだ選択できません。WARP モードはありますが、直接接続と予備経路の検証は完了していません。
desktop_tg_unavailable_short|Telegram WSS пока недоступен на ПК.|Telegram WSS is currently unavailable on desktop.|桌面版暂不支持 Telegram WSS。|Telegram WSS aún no está disponible en escritorio.|Telegram WSS غير متاح حاليًا على سطح المكتب.|Telegram WSS est indisponible sur ordinateur.|डेस्कटॉप पर Telegram WSS अभी उपलब्ध नहीं है।|Telegram WSS ainda não está disponível no desktop.|Telegram WSS ist auf dem Desktop noch nicht verfügbar.|デスクトップでは Telegram WSS はまだ利用できません。
desktop_gfvpn_notice|gfVPN v2 доступен в Linux x64. Добавьте ссылки серверов или подписок в настройках gfVPN.|gfVPN v2 is available on Linux x64. Add server or subscription links in gfVPN settings.|gfVPN v2 可在 Linux x64 上使用。请在 gfVPN 设置中添加服务器或订阅链接。|gfVPN v2 está disponible en Linux x64. Añade enlaces de servidores o suscripciones en los ajustes de gfVPN.|يتوفر gfVPN v2 على Linux x64. أضف روابط الخوادم أو الاشتراكات في إعدادات gfVPN.|gfVPN v2 est disponible sous Linux x64. Ajoutez des liens de serveurs ou d’abonnements dans les paramètres gfVPN.|gfVPN v2 Linux x64 पर उपलब्ध है। gfVPN सेटिंग में सर्वर या सदस्यता लिंक जोड़ें।|gfVPN v2 está disponível no Linux x64. Adicione links de servidores ou assinaturas nas configurações do gfVPN.|gfVPN v2 ist unter Linux x64 verfügbar. Fügen Sie Server- oder Abonnementlinks in den gfVPN-Einstellungen hinzu.|gfVPN v2 は Linux x64 で利用できます。gfVPN 設定でサーバーまたはサブスクリプションのリンクを追加してください。
desktop_gfvpn_unavailable|gfVPN v2 на ПК пока доступен только в Linux x64 (.deb)|gfVPN v2 on desktop is currently available only on Linux x64 (.deb).|桌面版 gfVPN v2 目前仅支持 Linux x64（.deb）。|gfVPN v2 en escritorio solo está disponible en Linux x64 (.deb).|يتوفر gfVPN v2 على سطح المكتب حاليًا على Linux x64 ‏(.deb) فقط.|gfVPN v2 sur ordinateur est actuellement disponible uniquement sous Linux x64 (.deb).|डेस्कटॉप पर gfVPN v2 अभी केवल Linux x64 (.deb) पर उपलब्ध है।|gfVPN v2 no desktop está disponível apenas no Linux x64 (.deb).|gfVPN v2 ist auf dem Desktop derzeit nur unter Linux x64 (.deb) verfügbar.|デスクトップ版 gfVPN v2 は現在 Linux x64（.deb）でのみ利用できます。
desktop_gfvpn_catalog_notice|Статичный каталог доступен только для просмотра. Для подключения добавьте ссылки серверов или подписок в настройках gfVPN.|The static catalog is read-only. To connect, add server or subscription links in gfVPN settings.|静态目录仅供查看。要连接，请在 gfVPN 设置中添加服务器或订阅链接。|El catálogo estático es de solo lectura. Para conectar, añade enlaces de servidores o suscripciones en los ajustes de gfVPN.|الكتالوج الثابت للعرض فقط. للاتصال، أضف روابط الخوادم أو الاشتراكات في إعدادات gfVPN.|Le catalogue statique est en lecture seule. Pour vous connecter, ajoutez des liens de serveurs ou d’abonnements dans les paramètres gfVPN.|स्थिर कैटलॉग केवल देखने के लिए है। कनेक्ट करने के लिए gfVPN सेटिंग में सर्वर या सदस्यता लिंक जोड़ें।|O catálogo estático é somente leitura. Para conectar, adicione links de servidores ou assinaturas nas configurações do gfVPN.|Der statische Katalog ist schreibgeschützt. Fügen Sie zum Verbinden Server- oder Abonnementlinks in den gfVPN-Einstellungen hinzu.|固定カタログは閲覧専用です。接続するには gfVPN 設定でサーバーまたはサブスクリプションのリンクを追加してください。
desktop_kill_linux|Защита действует во время активного полнотуннельного подключения: маршрут TUN блокирует обход VPN при сбое. Без активного подключения системный трафик не блокируется; настройка отдельно не отключается.|Protection applies during an active full-tunnel connection: the TUN route blocks VPN bypass on failure. Without an active connection, system traffic is not blocked. This setting cannot be disabled separately.|全隧道连接期间，TUN 路由在故障时阻止绕过 VPN。未连接时不阻止系统流量。此设置无法单独关闭。|La protección actúa durante una conexión de túnel completo: la ruta TUN impide eludir la VPN si falla. Sin conexión activa no se bloquea el tráfico. No se puede desactivar por separado.|تعمل الحماية أثناء اتصال النفق الكامل، ويمنع مسار TUN تجاوز VPN عند الفشل. دون اتصال نشط لا تُحظر حركة النظام. لا يمكن تعطيل الإعداد منفصلًا.|La protection agit pendant un tunnel complet actif. La route TUN bloque le contournement du VPN en cas de panne. Sans connexion active, le trafic reste libre. Ce réglage ne peut être désactivé séparément.|पूर्ण टनल कनेक्शन में TUN मार्ग विफलता पर VPN को बायपास होने से रोकता है। सक्रिय कनेक्शन बिना ट्रैफ़िक ब्लॉक नहीं होता। इसे अलग से बंद नहीं कर सकते।|A proteção atua no túnel completo ativo. A rota TUN impede contornar a VPN em caso de falha. Sem conexão ativa o tráfego não é bloqueado. Não é possível desativar separadamente.|Bei aktivem Volltunnel verhindert die TUN-Route bei einem Ausfall das Umgehen des VPN. Ohne aktive Verbindung wird kein Verkehr blockiert. Die Einstellung lässt sich nicht separat deaktivieren.|フルトンネル接続中は障害時に TUN 経路が VPN の迂回を防ぎます。未接続時は通信を遮断しません。この設定だけを無効にはできません。
desktop_kill_windows|Защита действует во время активного полнотуннельного подключения или режима обхода локальной сети: сетевые фильтры блокируют обход VPN при сбое. Без активного подключения трафик не блокируется; настройка отдельно не отключается.|Protection applies during an active full-tunnel connection or LAN bypass mode: network filters block VPN bypass on failure. Without an active connection, traffic is not blocked. This setting cannot be disabled separately.|全隧道或绕过局域网期间，网络过滤器在故障时阻止绕过 VPN。未连接时不阻止流量。此设置无法单独关闭。|La protección actúa en túnel completo o al omitir la LAN: los filtros impiden eludir la VPN si falla. Sin conexión activa no se bloquea el tráfico. No se puede desactivar por separado.|تعمل الحماية أثناء النفق الكامل أو تجاوز الشبكة المحلية، وتمنع المرشحات تجاوز VPN عند الفشل. دون اتصال نشط لا تُحظر الحركة. لا يمكن تعطيل الإعداد منفصلًا.|La protection agit pendant un tunnel complet ou le contournement LAN. Les filtres empêchent le contournement du VPN en cas de panne. Sans connexion active, le trafic reste libre. Ce réglage ne peut être désactivé séparément.|पूर्ण टनल या LAN बायपास में फ़िल्टर विफलता पर VPN बायपास रोकते हैं। सक्रिय कनेक्शन बिना ट्रैफ़िक ब्लॉक नहीं होता। इसे अलग से बंद नहीं कर सकते।|A proteção atua no túnel completo ou ao ignorar a LAN. Os filtros impedem contornar a VPN em caso de falha. Sem conexão ativa o tráfego não é bloqueado. Não é possível desativar separadamente.|Bei aktivem Volltunnel oder LAN-Umgehung verhindern Filter bei einem Ausfall das Umgehen des VPN. Ohne aktive Verbindung wird kein Verkehr blockiert. Die Einstellung lässt sich nicht separat deaktivieren.|フルトンネルまたは LAN 迂回中は障害時にフィルターが VPN の迂回を防ぎます。未接続時は通信を遮断しません。この設定だけを無効にはできません。
desktop_gfvpn_connect|Подключить gfVPN|Connect gfVPN|连接 gfVPN|Conectar gfVPN|اتصال gfVPN|Connecter gfVPN|gfVPN कनेक्ट करें|Conectar gfVPN|gfVPN verbinden|gfVPN に接続
desktop_gfvpn_disconnect|Отключить gfVPN|Disconnect gfVPN|断开 gfVPN|Desconectar gfVPN|قطع اتصال gfVPN|Déconnecter gfVPN|gfVPN डिस्कनेक्ट करें|Desconectar gfVPN|gfVPN trennen|gfVPN を切断
desktop_gfvpn_verified|Подключено; внешний трафик проверен|Connected; external traffic verified|已连接；外部流量已验证|Conectado; tráfico externo verificado|متصل؛ تم التحقق من حركة المرور الخارجية|Connecté ; trafic externe vérifié|कनेक्ट हो गया; बाहरी ट्रैफ़िक सत्यापित|Conectado; tráfego externo verificado|Verbunden; externer Datenverkehr geprüft|接続済み。外部通信を確認しました
desktop_gfvpn_failed|Ошибка соединения|Connection failed|连接失败|Error de conexión|فشل الاتصال|Échec de la connexion|कनेक्शन विफल|Falha na conexão|Verbindung fehlgeschlagen|接続エラー
desktop_gfvpn_finish_stop|Завершить отключение|Finish disconnecting|完成断开连接|Finalizar desconexión|إكمال قطع الاتصال|Terminer la déconnexion|डिस्कनेक्ट करना पूरा करें|Concluir desconexão|Trennung abschließen|切断を完了
desktop_gfvpn_unreachable|недоступен|unreachable|不可达|inaccesible|يتعذر الوصول|injoignable|पहुँच से बाहर|inacessível|nicht erreichbar|到達不能
desktop_gfvpn_latency_ms|%d мс|%d ms|%d 毫秒|%d ms|%d مللي ثانية|%d ms|%d मि.से.|%d ms|%d ms|%d ms
desktop_gfvpn_sources|Ссылки и подписки|Links and subscriptions|链接与订阅|Enlaces y suscripciones|الروابط والاشتراكات|Liens et abonnements|लिंक और सदस्यताएँ|Links e assinaturas|Links und Abonnements|リンクとサブスクリプション
desktop_gfvpn_links|Ссылки серверов (по одной на строку)|Server links (one per line)|服务器链接（每行一个）|Enlaces de servidores (uno por línea)|روابط الخوادم (رابط واحد في كل سطر)|Liens de serveurs (un par ligne)|सर्वर लिंक (प्रति पंक्ति एक)|Links de servidores (um por linha)|Server-Links (einer pro Zeile)|サーバーリンク（1 行に 1 件）
desktop_gfvpn_links_hint|vless://, vmess://, trojan://, hy2://, wireguard:// или конфиг WireGuard (WARP)|vless://, vmess://, trojan://, hy2://, wireguard:// or a WireGuard (WARP) config|vless://、vmess://、trojan://、hy2://、wireguard:// 或 WireGuard (WARP) 配置|vless://, vmess://, trojan://, hy2://, wireguard:// o configuración WireGuard (WARP)|vless:// أو vmess:// أو trojan:// أو hy2:// أو wireguard:// أو إعداد WireGuard (WARP)|vless://, vmess://, trojan://, hy2://, wireguard:// ou configuration WireGuard (WARP)|vless://, vmess://, trojan://, hy2://, wireguard:// या WireGuard (WARP) कॉन्फ़िगरेशन|vless://, vmess://, trojan://, hy2://, wireguard:// ou configuração WireGuard (WARP)|vless://, vmess://, trojan://, hy2://, wireguard:// oder WireGuard-Konfiguration (WARP)|vless://、vmess://、trojan://、hy2://、wireguard://、または WireGuard (WARP) 設定
desktop_gfvpn_subscription_urls|Адреса подписок (по одному на строку)|Subscription URLs (one per line)|订阅地址（每行一个）|URLs de suscripción (una por línea)|عناوين URL للاشتراكات (واحد في كل سطر)|URL d’abonnement (une par ligne)|सदस्यता URL (प्रति पंक्ति एक)|URLs de assinatura (uma por linha)|Abo-URLs (eine pro Zeile)|サブスクリプション URL（1 行に 1 件）
desktop_gfvpn_subscription_hint|Формат v2rayNG/Hiddify: список ссылок, обычный или base64.|v2rayNG/Hiddify format: plain or base64 link list.|v2rayNG/Hiddify 格式：普通或 base64 链接列表。|Formato v2rayNG/Hiddify: lista de enlaces en texto o base64.|تنسيق v2rayNG/Hiddify: قائمة روابط نصية أو base64.|Format v2rayNG/Hiddify : liste de liens en texte ou en base64.|v2rayNG/Hiddify प्रारूप: सामान्य या base64 लिंक सूची।|Formato v2rayNG/Hiddify: lista de links em texto ou base64.|v2rayNG/Hiddify-Format: Linkliste als Klartext oder base64.|v2rayNG/Hiddify 形式：通常のリンクリストまたは base64。
desktop_gfvpn_backend|Источник get_config: url;front;pubkey (необязательно)|get_config source: url;front;pubkey (optional)|get_config 来源：url;front;pubkey（可选）|Fuente get_config: url;front;pubkey (opcional)|مصدر get_config: url;front;pubkey (اختياري)|Source get_config : url;front;pubkey (facultatif)|get_config स्रोत: url;front;pubkey (वैकल्पिक)|Fonte get_config: url;front;pubkey (opcional)|get_config-Quelle: url;front;pubkey (optional)|get_config ソース：url;front;pubkey（任意）
desktop_gfvpn_api_key|Ключ доступа к get_config (необязательно)|get_config access key (optional)|get_config 访问密钥（可选）|Clave de acceso a get_config (opcional)|مفتاح الوصول إلى get_config (اختياري)|Clé d’accès get_config (facultatif)|get_config एक्सेस कुंजी (वैकल्पिक)|Chave de acesso get_config (opcional)|get_config-Zugriffsschlüssel (optional)|get_config アクセスキー（任意）
desktop_gfvpn_save_before_connect|Сохраните изменения перед подключением.|Save changes before connecting.|连接前请保存更改。|Guarda los cambios antes de conectar.|احفظ التغييرات قبل الاتصال.|Enregistrez les modifications avant de vous connecter.|कनेक्ट करने से पहले बदलाव सहेजें।|Salve as alterações antes de conectar.|Änderungen vor dem Verbinden speichern.|接続する前に変更を保存してください。
desktop_gfvpn_refresh|Обновить подписки|Refresh subscriptions|刷新订阅|Actualizar suscripciones|تحديث الاشتراكات|Actualiser les abonnements|सदस्यताएँ रीफ़्रेश करें|Atualizar assinaturas|Abonnements aktualisieren|サブスクリプションを更新
desktop_gfvpn_refreshing_background|Подписки обновляются в фоне.|Updating subscriptions in the background.|正在后台更新订阅。|Actualizando suscripciones en segundo plano.|يتم تحديث الاشتراكات في الخلفية.|Actualisation des abonnements en arrière-plan.|सदस्यताएँ बैकग्राउंड में अपडेट हो रही हैं।|Atualizando assinaturas em segundo plano.|Abonnements werden im Hintergrund aktualisiert.|バックグラウンドでサブスクリプションを更新しています。
desktop_gfvpn_shared_policy|gfVPN используется правилами маршрутизации. Управляйте общим подключением на главном экране.|gfVPN is in use by routing rules. Manage the shared connection on the home screen.|路由规则正在使用 gfVPN。请在主屏幕管理共享连接。|Las reglas de enrutamiento usan gfVPN. Gestiona la conexión compartida en la pantalla de inicio.|تستخدم قواعد التوجيه gfVPN. أدر الاتصال المشترك من الشاشة الرئيسية.|gfVPN est utilisé par les règles de routage. Gérez la connexion partagée depuis l’écran d’accueil.|रूटिंग नियम gfVPN का उपयोग कर रहे हैं। साझा कनेक्शन होम स्क्रीन से प्रबंधित करें।|O gfVPN está em uso pelas regras de roteamento. Gerencie a conexão compartilhada na tela inicial.|gfVPN wird von Routingregeln verwendet. Verwalten Sie die gemeinsame Verbindung auf dem Startbildschirm.|ルーティングルールで gfVPN を使用中です。共有接続はホーム画面で管理してください。
desktop_gfvpn_runtime_description|gfVPN v2 запускает Xray-core (VLESS, Reality, VMess, Trojan), hysteria2 или WireGuard (WARP) для выбранного сервера и пропускает трафик через маршрутизацию Ozero.|gfVPN v2 runs Xray-core (VLESS, Reality, VMess, Trojan), hysteria2 or WireGuard (WARP) for the selected server and routes traffic through Ozero.|gfVPN v2 为所选服务器运行 Xray-core（VLESS、Reality、VMess、Trojan）、hysteria2 或 WireGuard (WARP)，并使用 Ozero 路由流量。|gfVPN v2 ejecuta Xray-core (VLESS, Reality, VMess, Trojan), hysteria2 o WireGuard (WARP) para el servidor elegido y enruta el tráfico mediante Ozero.|يشغّل gfVPN v2 محرك Xray-core ‏(VLESS وReality وVMess وTrojan) أو hysteria2 أو WireGuard (WARP) للخادم المحدد ويوجّه حركة المرور عبر Ozero.|gfVPN v2 utilise Xray-core (VLESS, Reality, VMess, Trojan), hysteria2 ou WireGuard (WARP) pour le serveur choisi et achemine le trafic via Ozero.|gfVPN v2 चुने गए सर्वर के लिए Xray-core (VLESS, Reality, VMess, Trojan), hysteria2 या WireGuard (WARP) चलाता है और Ozero के ज़रिए ट्रैफ़िक रूट करता है।|O gfVPN v2 executa Xray-core (VLESS, Reality, VMess, Trojan), hysteria2 ou WireGuard (WARP) para o servidor selecionado e encaminha o tráfego pelo Ozero.|gfVPN v2 verwendet für den gewählten Server Xray-core (VLESS, Reality, VMess, Trojan), hysteria2 oder WireGuard (WARP) und leitet den Datenverkehr über Ozero.|gfVPN v2 は選択したサーバーに Xray-core (VLESS、Reality、VMess、Trojan)、hysteria2、または WireGuard (WARP) を使用し、Ozero 経由で通信をルーティングします。
desktop_gfvpn_auto_toggle|Использовать в Auto-режиме|Use in Auto mode|在自动模式中使用|Usar en modo automático|الاستخدام في الوضع التلقائي|Utiliser en mode Auto|ऑटो मोड में इस्तेमाल करें|Usar no modo automático|Im Auto-Modus verwenden|自動モードで使用
desktop_gfvpn_add_source|Добавьте ссылку на сервер или подписку.|Add a server or subscription link.|添加服务器或订阅链接。|Añade un enlace de servidor o suscripción.|أضف رابط خادم أو اشتراك.|Ajoutez un lien de serveur ou d’abonnement.|सर्वर या सदस्यता लिंक जोड़ें।|Adicione um link de servidor ou assinatura.|Server- oder Abo-Link hinzufügen.|サーバーまたはサブスクリプションのリンクを追加してください。
desktop_gfvpn_load_source|Подключитесь или обновите подписки, чтобы загрузить серверы.|Connect or refresh subscriptions to load servers.|连接或刷新订阅以加载服务器。|Conéctate o actualiza las suscripciones para cargar los servidores.|اتصل أو حدّث الاشتراكات لتحميل الخوادم.|Connectez-vous ou actualisez les abonnements pour charger les serveurs.|सर्वर लोड करने के लिए कनेक्ट करें या सदस्यताएँ रीफ़्रेश करें।|Conecte-se ou atualize as assinaturas para carregar os servidores.|Verbinden Sie sich oder aktualisieren Sie die Abonnements, um Server zu laden.|接続するかサブスクリプションを更新して、サーバーを読み込んでください。
desktop_singbox_auto_candidates|Доступные серверы: %d|Available servers: %d|可用服务器：%d|Servidores disponibles: %d|الخوادم المتاحة: %d|Serveurs disponibles : %d|उपलब्ध सर्वर: %d|Servidores disponíveis: %d|Verfügbare Server: %d|利用可能なサーバー: %d
desktop_singbox_auto_unavailable|Нет доступных маршрутов. Проверьте подписки и цепочку.|No routes available. Check subscriptions and chain.|无可用路由。检查订阅和链路。|No hay rutas disponibles. Revisa las suscripciones y la cadena.|لا توجد مسارات متاحة. تحقق من الاشتراكات والسلسلة.|Aucune route disponible. Vérifiez les abonnements et la chaîne.|कोई मार्ग उपलब्ध नहीं है। सदस्यताएँ और श्रृंखला जाँचें।|Nenhuma rota disponível. Verifique assinaturas e cadeia.|Keine Routen verfügbar. Prüfe Abos und Kette.|利用可能なルートがありません。購読とチェーンを確認してください。
desktop_gfvpn_fastest|Авто — самый быстрый доступный|Auto — fastest available|自动 — 最快可用服务器|Automático — el más rápido disponible|تلقائي — الأسرع المتاح|Auto — le plus rapide disponible|ऑटो — सबसे तेज़ उपलब्ध|Automático — o mais rápido disponível|Auto — schnellster verfügbarer Server|自動 — 利用可能な最速サーバー
desktop_gfvpn_country_label|Страна: %s|Country: %s|国家/地区：%s|País: %s|البلد: %s|Pays : %s|देश: %s|País: %s|Land: %s|国：%s
desktop_gfvpn_measure|Проверить задержку|Measure latency|测量延迟|Medir latencia|قياس زمن الاستجابة|Mesurer la latence|विलंबता मापें|Medir latência|Latenz messen|遅延を測定
""".trimIndent().lineSequence().associate { line ->
    val fields = line.split('|')
    require(fields.size == desktopLabelLanguages.size + 1)
    fields.first() to desktopLabelLanguages.indices.associate { index ->
        desktopLabelLanguages[index] to fields[index + 1]
    }
}

/** Resolved UI language tag (see [DesktopStrings.resolveTag]); Russian matches Android's default resources. */
internal val LocalDesktopLanguageTag = staticCompositionLocalOf { "ru" }

@Composable
@ReadOnlyComposable
internal fun desktopString(name: String, vararg args: Any): String =
    DesktopStrings.get(name, LocalDesktopLanguageTag.current, *args)

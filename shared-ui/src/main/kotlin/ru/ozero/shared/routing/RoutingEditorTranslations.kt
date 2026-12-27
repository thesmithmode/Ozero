package ru.ozero.shared.routing

private val routingEditorLanguages = listOf("ru", "en", "zh-CN", "es", "ar", "fr", "hi", "pt", "de", "ja")

private val routingEditorTranslations = """
catalog_heading|GeoIP / GeoSite и списки правил|GeoIP / GeoSite and rule sets|GeoIP / GeoSite 和规则集|GeoIP / GeoSite y conjuntos de reglas|GeoIP / GeoSite ومجموعات القواعد|GeoIP / GeoSite et ensembles de règles|GeoIP / GeoSite और नियम सेट|GeoIP / GeoSite e conjuntos de regras|GeoIP / GeoSite und Regelsätze|GeoIP / GeoSite とルールセット
catalog_selected|Выбранные списки|Selected rule sets|已选规则集|Conjuntos seleccionados|مجموعات القواعد المحددة|Ensembles sélectionnés|चुने गए नियम सेट|Conjuntos selecionados|Ausgewählte Regelsätze|選択したルールセット
catalog_more|Ещё {count} — уточните поиск|{count} more — refine the search|还有 {count} 项 — 请细化搜索|{count} más — refine la búsqueda|{count} إضافية — حدد البحث|{count} autres — affinez la recherche|{count} और — खोज को सीमित करें|Mais {count} — refine a pesquisa|{count} weitere — Suche verfeinern|他 {count} 件 — 検索を絞り込む
catalog_none|Других совпадений нет|No other matches|没有其他匹配项|No hay más coincidencias|لا توجد نتائج أخرى|Aucune autre correspondance|अन्य परिणाम नहीं मिले|Nenhum outro resultado|Keine weiteren Treffer|他に一致はありません
process_name|Процессы (имя файла)|Processes (file name)|进程（文件名）|Procesos (nombre de archivo)|العمليات (اسم الملف)|Processus (nom du fichier)|प्रक्रियाएं (फ़ाइल नाम)|Processos (nome do arquivo)|Prozesse (Dateiname)|プロセス（ファイル名）
process_path|Процессы (полный путь)|Processes (full path)|进程（完整路径）|Procesos (ruta completa)|العمليات (المسار الكامل)|Processus (chemin complet)|प्रक्रियाएं (पूरा पथ)|Processos (caminho completo)|Prozesse (vollständiger Pfad)|プロセス（フルパス）
process_uid|UID пользователей Linux|Linux user IDs|Linux 用户 UID|UID de usuarios de Linux|معرفات مستخدمي Linux|UID des utilisateurs Linux|Linux उपयोगकर्ता UID|UIDs de usuários Linux|Linux-Benutzer-UIDs|Linux ユーザー UID
process_help|Правила по процессам работают для программ текущего пользователя; службы других пользователей выбирайте по UID.|Process rules apply to programs of the current user; select services of other users by UID.|进程规则适用于当前用户的程序；请按 UID 选择其他用户的服务。|Las reglas de procesos se aplican a programas del usuario actual; seleccione los servicios de otros usuarios por UID.|تنطبق قواعد العمليات على برامج المستخدم الحالي؛ اختر خدمات المستخدمين الآخرين باستخدام UID.|Les règles de processus concernent les programmes de l’utilisateur actuel ; sélectionnez les services des autres utilisateurs par UID.|प्रक्रिया नियम वर्तमान उपयोगकर्ता के प्रोग्राम पर लागू होते हैं; अन्य उपयोगकर्ताओं की सेवाएं UID से चुनें।|As regras de processo aplicam-se aos programas do usuário atual; selecione serviços de outros usuários pelo UID.|Prozessregeln gelten für Programme des aktuellen Benutzers; wählen Sie Dienste anderer Benutzer über die UID.|プロセスルールは現在のユーザーのプログラムに適用されます。他のユーザーのサービスは UID で選択してください。
match|Совпадение условий|Match conditions|匹配条件|Coincidencia de condiciones|مطابقة الشروط|Correspondance des conditions|शर्तों का मिलान|Correspondência de condições|Bedingungen erfüllen|条件の一致
any|Любое условие|Any condition|任一条件|Cualquier condición|أي شرط|Une condition|कोई भी शर्त|Qualquer condição|Eine Bedingung|いずれかの条件
all|Все типы условий|All condition types|所有条件类型|Todos los tipos de condición|كل أنواع الشروط|Tous les types de conditions|सभी प्रकार की शर्तें|Todos os tipos de condição|Alle Bedingungstypen|すべての条件の種類
catalog|Каталог|Catalog|目录|Catálogo|الدليل|Catalogue|कैटलॉग|Catálogo|Katalog|カタログ
search|Поиск по каталогу|Search catalog|搜索目录|Buscar en el catálogo|البحث في الدليل|Rechercher dans le catalogue|कैटलॉग खोजें|Pesquisar no catálogo|Katalog durchsuchen|カタログを検索
domains|Домены (точное совпадение)|Domains (exact match)|域名（完全匹配）|Dominios (coincidencia exacta)|النطاقات (مطابقة تامة)|Domaines (correspondance exacte)|डोमेन (सटीक मिलान)|Domínios (correspondência exata)|Domains (exakte Übereinstimmung)|ドメイン（完全一致）
suffixes|Домены с поддоменами|Domains including subdomains|域名及其子域名|Dominios con subdominios|النطاقات والنطاقات الفرعية|Domaines et sous-domaines|उपडोमेन सहित डोमेन|Domínios com subdomínios|Domains mit Subdomains|サブドメインを含むドメイン
keywords|Ключевые слова в домене|Domain keywords|域名关键词|Palabras clave del dominio|كلمات النطاق المفتاحية|Mots-clés du domaine|डोमेन के कीवर्ड|Palavras-chave do domínio|Domain-Schlüsselwörter|ドメインのキーワード
regex|Регулярные выражения|Regular expressions|正则表达式|Expresiones regulares|التعبيرات النمطية|Expressions régulières|रेगुलर एक्सप्रेशन|Expressões regulares|Reguläre Ausdrücke|正規表現
ip|IP-адреса и подсети|IP addresses and subnets|IP 地址和子网|Direcciones IP y subredes|عناوين IP والشبكات الفرعية|Adresses IP et sous-réseaux|IP पते और सबनेट|Endereços IP e sub-redes|IP-Adressen und Subnetze|IP アドレスとサブネット
ports|Порты (443 или 1000:2000)|Ports (443 or 1000:2000)|端口（443 或 1000:2000）|Puertos (443 o 1000:2000)|المنافذ (443 أو 1000:2000)|Ports (443 ou 1000:2000)|पोर्ट (443 या 1000:2000)|Portas (443 ou 1000:2000)|Ports (443 oder 1000:2000)|ポート（443 または 1000:2000）
network|Сеть|Network|网络|Red|الشبكة|Réseau|नेटवर्क|Rede|Netzwerk|ネットワーク
protocols|Протоколы|Protocols|协议|Protocolos|البروتوكولات|Protocoles|प्रोटोकॉल|Protocolos|Protokolle|プロトコル
save|Сохранить|Save|保存|Guardar|حفظ|Enregistrer|सेव करें|Salvar|Speichern|保存
cancel|Отмена|Cancel|取消|Cancelar|إلغاء|Annuler|रद्द करें|Cancelar|Abbrechen|キャンセル
routing_region_title|Регион|Region|地区|Región|المنطقة|Région|क्षेत्र|Região|Region|地域
routing_region_none|Без региона|No region|无地区|Sin región|بلا منطقة|Aucune région|कोई क्षेत्र नहीं|Sem região|Keine Region|地域なし
routing_region_choose|Выбрать|Choose|选择|Elegir|اختيار|Choisir|चुनें|Escolher|Auswählen|選択
routing_region_dialog_title|Выберите регион|Choose a region|选择地区|Elegir región|اختر منطقة|Choisir une région|क्षेत्र चुनें|Escolha uma região|Region auswählen|地域を選択
routing_region_search_hint|Страна или код ISO|Country or ISO code|国家或 ISO 代码|País o código ISO|الدولة أو رمز ISO|Pays ou code ISO|देश या ISO कोड|País ou código ISO|Land oder ISO-Code|国または ISO コード
routing_region_no_results|Нет совпадений|No matching countries|没有匹配的国家|No hay países coincidentes|لا توجد دول مطابقة|Aucun pays correspondant|कोई देश नहीं मिला|Nenhum país correspondente|Keine passenden Länder|一致する国がありません
routing_region_cancel|Отмена|Cancel|取消|Cancelar|إلغاء|Annuler|रद्द करें|Cancelar|Abbrechen|キャンセル
""".trimIndent().lines().associate { line ->
    val columns = line.split('|')
    columns.first() to routingEditorLanguages.zip(columns.drop(1)).toMap()
}

fun routingEditorText(key: String, languageTag: String): String =
    requireNotNull(routingEditorTextOrNull(key, languageTag))

fun routingEditorTextOrNull(key: String, languageTag: String): String? {
    val labels = routingEditorTranslations[key] ?: return null
    val language = if (languageTag.startsWith("zh", ignoreCase = true)) "zh-CN" else languageTag.substringBefore('-')
    return labels[language] ?: labels.getValue("en")
}

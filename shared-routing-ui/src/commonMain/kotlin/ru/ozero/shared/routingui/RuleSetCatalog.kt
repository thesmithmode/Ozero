package ru.ozero.shared.routingui

/** Where a catalog rule-set comes from. */
enum class RuleSetOrigin(val attribution: String) {
    RUNETFREEDOM("runetfreedom/russia-v2ray-rules-dat, GPL-3.0"),
    KARING("KaringX/karing-ruleset"),
}

/**
 * One binary sing-box rule-set (.srs) in the built-in catalog.
 *
 * [bundled] entries ship inside the desktop package (`/usr/lib/ozero/rulesets`) and are refreshed daily
 * into the user state directory; the others are downloaded on demand the first time a group uses them.
 */
data class RuleSetEntry(
    /** `geosite` or `geoip`. */
    val family: String,
    val name: String,
    val title: String,
    val origin: RuleSetOrigin,
    val bundled: Boolean,
) {
    /** Stable catalog identifier: `geosite:telegram`, or `karing:geosite:malware` for Karing lists. */
    val id: String
        get() = (if (origin == RuleSetOrigin.KARING) "karing:" else "") + "$family:$name"

    val kind: RuleSetKind get() = if (family == "geoip") RuleSetKind.IP else RuleSetKind.DOMAIN

    /** File name of the rule-set in the package and in the local cache. */
    val fileName: String get() = "${family}-${name}.srs"

    /** Tag of the rule-set inside the generated sing-box configuration. */
    val tag: String
        get() = "rs-" + (if (origin == RuleSetOrigin.KARING) "karing-" else "") +
            "$family-$name".replace("!", "not-").replace("@", "-at-")

    val url: String
        get() = when (origin) {
            RuleSetOrigin.RUNETFREEDOM ->
                "https://raw.githubusercontent.com/runetfreedom/russia-v2ray-rules-dat/release/sing-box/" +
                    "rule-set-$family/$family-$name.srs"
            RuleSetOrigin.KARING ->
                "https://raw.githubusercontent.com/KaringX/karing-ruleset/sing/geo/$family/$name.srs"
        }

    /** Cache file name; Karing entries are prefixed so they never collide with runetfreedom ones. */
    val cacheFileName: String get() = if (origin == RuleSetOrigin.KARING) "karing-$fileName" else fileName
}

object RuleSetCatalog {
    private fun rf(id: String, title: String, bundled: Boolean = true) = RuleSetEntry(
        family = id.substringBefore(':'),
        name = id.substringAfter(':'),
        title = title,
        origin = RuleSetOrigin.RUNETFREEDOM,
        bundled = bundled,
    )

    private fun karing(id: String, title: String) = RuleSetEntry(
        family = id.substringBefore(':'),
        name = id.substringAfter(':'),
        title = title,
        origin = RuleSetOrigin.KARING,
        bundled = false,
    )

    val entries: List<RuleSetEntry> = listOf(
        rf("geosite:ru-blocked", "Заблокированные в России сайты"),
        rf("geosite:ru-blocked-all", "Все известные заблокированные сайты (700 тыс., большой)", bundled = false),
        rf("geoip:ru-blocked", "Заблокированные в России IP"),
        rf("geoip:ru-blocked-community", "Заблокированные IP (сообщество)"),
        rf("geosite:ru-available-only-inside", "Сайты, доступные только из России"),
        rf("geosite:category-ru", "Российские сайты"),
        rf("geosite:category-gov-ru", "Госсайты России"),
        rf("geoip:ru", "IP-адреса России"),
        rf("geosite:yandex", "Яндекс"),
        rf("geosite:vk", "ВКонтакте"),
        rf("geosite:mailru", "Mail.ru"),
        rf("geosite:google", "Google"),
        rf("geoip:google", "Google (IP)"),
        rf("geosite:youtube", "YouTube"),
        rf("geosite:telegram", "Telegram"),
        rf("geoip:telegram", "Telegram (IP)"),
        rf("geosite:whatsapp", "WhatsApp"),
        rf("geosite:discord", "Discord"),
        rf("geosite:openai", "OpenAI / ChatGPT"),
        rf("geosite:category-ai-!cn", "Нейросети (ИИ-сервисы)"),
        rf("geosite:github", "GitHub"),
        rf("geosite:instagram", "Instagram"),
        rf("geosite:facebook", "Facebook"),
        rf("geoip:facebook", "Facebook (IP)"),
        rf("geosite:meta", "Meta"),
        rf("geosite:twitter", "Twitter"),
        rf("geosite:x", "X"),
        rf("geoip:twitter", "Twitter (IP)"),
        rf("geosite:tiktok", "TikTok"),
        rf("geosite:netflix", "Netflix"),
        rf("geoip:netflix", "Netflix (IP)"),
        rf("geosite:microsoft", "Microsoft"),
        rf("geosite:apple", "Apple"),
        rf("geosite:steam", "Steam"),
        rf("geosite:twitch", "Twitch"),
        rf("geosite:spotify", "Spotify"),
        rf("geoip:cloudflare", "Cloudflare (IP)"),
        rf("geosite:category-ads", "Реклама"),
        rf("geosite:category-ads-all", "Реклама — полный список (большой)", bundled = false),
        rf("geosite:win-spy", "Телеметрия Windows"),
        karing("geosite:malware", "Вредоносные сайты"),
        karing("geoip:malware", "Вредоносные IP"),
        karing("geosite:phishing", "Фишинг"),
        karing("geoip:phishing", "Фишинг (IP)"),
        karing("geosite:cryptominers", "Криптомайнеры"),
    )

    private val byId: Map<String, RuleSetEntry> = entries.associateBy(RuleSetEntry::id)

    val bundled: List<RuleSetEntry> get() = entries.filter(RuleSetEntry::bundled)

    fun find(id: String): RuleSetEntry? = byId[id]

    /** Case-insensitive search over identifiers and Russian titles for the catalog picker. */
    fun search(query: String): List<RuleSetEntry> {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return entries
        return entries.filter { needle in it.id.lowercase() || needle in it.title.lowercase() }
    }
}

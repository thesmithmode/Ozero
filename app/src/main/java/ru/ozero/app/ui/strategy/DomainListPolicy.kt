package ru.ozero.app.ui.strategy

/** Platform-neutral built-in domain selection used by both Android and desktop. */
object DomainListPolicy {
    val BUILT_IN_CONFIGS: List<Triple<String, String, Boolean>> = listOf(
        Triple("general", "General", true),
        Triple("youtube_lite", "YouTube (основные)", true),
        Triple("telegram_lite", "Telegram (основные)", true),
        Triple("instagram_lite", "Instagram (основные)", true),
        Triple("googlevideo", "Google Video", true),
        Triple("youtube", "YouTube (все домены)", false),
        Triple("cloudflare", "Cloudflare", false),
        Triple("discord", "Discord", false),
        Triple("social", "Social Media", false),
        Triple("telegram", "Telegram (все домены)", false),
    )
    private val YOUTUBE_FRONTDOOR_DOMAINS = setOf("youtube.com", "www.youtube.com", "youtu.be")
    private val REQUIRED_YOUTUBE_MEDIA_DOMAINS = listOf("manifest.googlevideo.com")

    fun activeDomains(lists: List<DomainList>): List<String> {
        val domains = lists.filter { it.isActive }
            .flatMap { it.domains }
            .distinct()
        return withRequiredMediaDomains(domains).distinct()
    }

    private fun withRequiredMediaDomains(domains: List<String>): List<String> {
        val normalized = domains.map { it.lowercase() }
        val hasYoutubeFrontdoor = normalized.any { it in YOUTUBE_FRONTDOOR_DOMAINS }
        val hasYoutubeMedia = normalized.any { it == "googlevideo.com" || it.endsWith(".googlevideo.com") }
        return if (hasYoutubeFrontdoor && !hasYoutubeMedia) {
            domains + REQUIRED_YOUTUBE_MEDIA_DOMAINS
        } else {
            domains
        }
    }
}

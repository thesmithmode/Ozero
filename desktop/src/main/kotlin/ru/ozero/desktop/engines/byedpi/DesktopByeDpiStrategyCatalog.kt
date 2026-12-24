package ru.ozero.desktop.engines.byedpi

import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.enginebyedpi.strategy.ByeDpiStrategiesParser

internal data class DesktopByeDpiStrategyCandidate(
    val original: String,
    /** A null command cannot be launched by the verified desktop argument contract. */
    val arguments: String?,
)

internal data class DesktopByeDpiProbeDomainList(val id: String, val name: String, val domains: List<String>)

/** The shipped Android strategy and website lists, not an independent set of guessed DPI commands. */
internal object DesktopByeDpiStrategyCatalog {
    private const val ROOT = "ozero-android-assets/byedpi"
    private val inlineHex = Regex("""-l:"((?:\\x[0-9A-Fa-f]{2})+)""" + "\"")
    val choices = listOf(
        "general" to "General",
        "youtube_lite" to "YouTube",
        "telegram_lite" to "Telegram",
        "instagram_lite" to "Instagram",
        "googlevideo" to "Google Video",
        "youtube" to "YouTube (all domains)",
        "cloudflare" to "Cloudflare",
        "discord" to "Discord",
        "social" to "Social Media",
        "telegram" to "Telegram (all domains)",
    )

    fun candidates(): List<DesktopByeDpiStrategyCandidate> = parseCandidates(resource("proxytest_strategies.list"))

    internal fun parseCandidates(content: String): List<DesktopByeDpiStrategyCandidate> =
        ByeDpiStrategiesParser.parse(content).map { strategy ->
            // Android's bundled parser quotes the SNI placeholder and the asset
            // quotes inline hex payloads for a shell-like grammar. Desktop passes
            // argv directly. Normalize ONLY those known asset formats.
            val sni = ByeDpiStrategiesParser.DEFAULT_SNI
            val command = inlineHex.replace(strategy.command.replace("\"$sni\"", sni)) { "-l:" + it.groupValues[1] }
            val supported = ByeDpiDesktopArguments.parse(command)?.joinToString(" ")
                ?.takeIf { args -> runCatching { DesktopByeDpiSettings(args = args).runtimeConfig() }.isSuccess }
            DesktopByeDpiStrategyCandidate(strategy.command, supported)
        }.distinctBy { it.arguments ?: it.original }

    fun domainLists(): List<DesktopByeDpiProbeDomainList> = choices.map { (id, name) ->
        val domains = resource("proxytest_$id.sites").lineSequence().map(String::trim)
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .filter(ByeDpiDesktopArguments::isDomain).distinct().toList()
        DesktopByeDpiProbeDomainList(id, name, domains)
    }

    private fun resource(name: String): String =
        requireNotNull(javaClass.classLoader.getResourceAsStream("$ROOT/$name")) {
            "The bundled Android ByeDPI strategy assets are missing."
        }.use { it.readBytes().decodeToString() }
}

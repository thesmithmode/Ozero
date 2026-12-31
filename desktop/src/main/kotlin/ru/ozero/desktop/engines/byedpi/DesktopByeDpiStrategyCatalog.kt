package ru.ozero.desktop.engines.byedpi

import ru.ozero.app.ui.strategy.DomainList
import ru.ozero.app.ui.strategy.DomainListPolicy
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
    val choices = DomainListPolicy.BUILT_IN_CONFIGS.map { (id, name, _) -> id to name }
    val defaultGroups = DomainListPolicy.BUILT_IN_CONFIGS.filter { it.third }.map { it.first }.toSet()
    private val bundledDomainLists by lazy { loadDomainLists() }

    fun domainLists(): List<DesktopByeDpiProbeDomainList> = bundledDomainLists

    fun selectionId(selected: Set<String>, groups: List<DesktopByeDpiProbeDomainList> = domainLists()): String =
        groups.filter { it.id in selected }.joinToString("+") { it.id }

    fun selectedGroup(
        id: String,
        groups: List<DesktopByeDpiProbeDomainList> = domainLists(),
    ): DesktopByeDpiProbeDomainList? {
        if (id.isEmpty() || id.length > 512) return null
        val selected = id.split("+").toSet()
        if (selectionId(selected, groups) != id) return null
        val matching = groups.filter { it.id in selected }
        val domains = DomainListPolicy.activeDomains(matching.map { DomainList(it.id, it.name, it.domains) })
        if (domains.isEmpty() || domains.size > DesktopByeDpiStrategyScan.MAX_HOSTS) return null
        return DesktopByeDpiProbeDomainList(id, matching.joinToString(" + ") { it.name }, domains)
    }

    fun candidates(): List<DesktopByeDpiStrategyCandidate> = parseCandidates(resource("proxytest_strategies.list"))

    internal fun parseCandidates(content: String): List<DesktopByeDpiStrategyCandidate> =
        ByeDpiStrategiesParser.parse(content).map { strategy ->
            // Android's bundled parser quotes the SNI placeholder and the asset
            // quotes inline hex payloads for a shell-like grammar. Desktop passes
            // argv directly. Normalize ONLY those known asset formats.
            val sni = ByeDpiStrategiesParser.DEFAULT_SNI
            val command = inlineHex.replace(strategy.command.replace("\"$sni\"", sni)) { "-l:" + it.groupValues[1] }
            candidate(command).copy(original = strategy.command)
        }.distinctBy { it.arguments ?: it.original }

    fun candidate(command: String): DesktopByeDpiStrategyCandidate {
        val supported = ByeDpiDesktopArguments.parse(command)?.joinToString(" ")
            ?.takeIf { args -> runCatching { DesktopByeDpiSettings(args = args).runtimeConfig() }.isSuccess }
        return DesktopByeDpiStrategyCandidate(command, supported)
    }

    private fun loadDomainLists(): List<DesktopByeDpiProbeDomainList> = choices.map { (id, name) ->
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

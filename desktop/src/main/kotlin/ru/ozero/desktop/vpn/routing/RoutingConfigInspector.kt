package ru.ozero.desktop.vpn.routing

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RuleSetCatalog
import ru.ozero.shared.routingui.RuleSetKind

/** Answers whether a domain belongs to a binary sing-box rule-set file. */
fun interface RuleSetDomainMatcher {
    fun matches(ruleSetPath: String, domain: String): Boolean

    companion object {
        /** Matcher that cannot look inside rule-sets; list-only groups never match. */
        val Unavailable = RuleSetDomainMatcher { _, _ -> false }
    }
}

/** Asks the bundled sing-box (`rule-set match`) whether a domain is in a rule-set. */
class SingboxRuleSetDomainMatcher(
    private val executable: Path,
    private val libraryDirectory: Path? = null,
    private val timeoutSeconds: Long = 10,
) : RuleSetDomainMatcher {
    override fun matches(ruleSetPath: String, domain: String): Boolean =
        matches(ruleSetPath, domain, ProcessBuilder::start)

    internal fun matches(ruleSetPath: String, domain: String, launch: (ProcessBuilder) -> Process): Boolean {
        val command = ProcessBuilder(executable.toString(), "rule-set", "match", "-f", "binary", ruleSetPath, domain)
            .redirectErrorStream(true)
            .apply { libraryDirectory?.let { environment()["LD_LIBRARY_PATH"] = it.toString() } }
        val process = launch(command)
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().use { it.readText().take(MAX_OUTPUT) }
        check(process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            "sing-box rule-set match timed out"
        }
        check(process.exitValue() == 0) { "sing-box rule-set match failed" }
        return output.lineSequence().any { it.trim().startsWith("match rules") }
    }

    private companion object {
        const val MAX_OUTPUT = 64 * 1024
    }
}

/** Result of «Проверить домен/процесс»: the first matching group, or null when the final action applies. */
data class RoutingCheckResult(
    val group: RoutingGroup?,
    val action: RoutingGroupAction,
    /** Catalog or remote lists that were skipped because they are not downloaded yet. */
    val missingRuleSets: List<String> = emptyList(),
    val uncertainGroup: RoutingGroup? = null,
)

/** Read-only questions about a v3 routing config that the UI and connection planning need. */
object RoutingConfigInspector {
    /** Engines that must run for [config]: the active engine plus every engine named by enabled groups. */
    fun requiredEngineIds(config: RoutingConfig, activeEngineId: String): Set<String> = buildSet {
        add(activeEngineId)
        config.finalAction.engineId?.let(::add)
        config.enabledGroups.mapNotNullTo(this) { it.action.engineId }
    }

    /** Walks enabled groups in order like sing-box would for a connection to [domain] (domain matchers only). */
    fun checkDomain(
        config: RoutingConfig,
        domain: String,
        files: RoutingRuleSetFiles,
        matcher: RuleSetDomainMatcher,
    ): RoutingCheckResult {
        val host =
            requireNotNull(DesktopRoutingConfigJson.canonicalDomain(domain)) { "Введите домен, например telegram.org" }
        val missing = mutableListOf<String>()
        config.enabledGroups.forEach { group ->
            val sources = group.sources
            val kinds = listOf(
                ruleSetKind(group, host, files, matcher, missing),
                sources.domains.takeIf { it.isNotEmpty() }?.let { host in it },
                sources.domainSuffixes.takeIf { it.isNotEmpty() }?.let { list -> list.any { suffixMatches(host, it) } },
                sources.domainKeywords.takeIf { it.isNotEmpty() }?.let { list -> list.any { it in host } },
                sources.domainRegexes.takeIf {
                    it.isNotEmpty()
                }?.let { list -> list.any { Regex(it).containsMatchIn(host) } },
            )
            if (matches(group, kinds)) return RoutingCheckResult(group, group.action, missing.distinct())
        }
        return RoutingCheckResult(null, config.finalAction, missing.distinct())
    }

    /** Walks enabled groups for a program given by file name (`telegram-desktop`) or absolute path. */
    fun checkProcess(config: RoutingConfig, process: String): RoutingCheckResult {
        val value = process.trim()
        require(value.isNotEmpty()) { "Введите имя процесса или полный путь" }
        val name = value.substringAfterLast('/').substringAfterLast('\\')
        val isPath = value.startsWith("/") || Regex("[A-Za-z]:\\\\.*").matches(value)
        config.enabledGroups.forEach { group ->
            val sources = group.sources
            val names = sources.processNames.takeIf { it.isNotEmpty() }?.let { name in it }
            val paths = sources.processPaths.takeIf { it.isNotEmpty() }?.let { candidates ->
                when {
                    isPath -> value in candidates
                    candidates.none { it.substringAfterLast('/').substringAfterLast('\\') == name } -> false
                    else -> null
                }
            }
            val processKinds = listOf(names, paths)
            val processCount = listOf(sources.processNames, sources.processPaths).count { it.isNotEmpty() }
            val unknown = sources.matcherCount() > processCount ||
                (sources.processPaths.isNotEmpty() && paths == null)
            val matched = if (group.matchAll) {
                !unknown && processCount > 0 && processKinds.filterNotNull().all { it }
            } else {
                processKinds.any { it == true }
            }
            if (matched) return RoutingCheckResult(group, group.action)
            val indeterminate = unknown && (!group.matchAll || processKinds.none { it == false })
            if (indeterminate) return RoutingCheckResult(null, config.finalAction, uncertainGroup = group)
        }
        return RoutingCheckResult(null, config.finalAction)
    }

    private fun ruleSetKind(
        group: RoutingGroup,
        host: String,
        files: RoutingRuleSetFiles,
        matcher: RuleSetDomainMatcher,
        missing: MutableList<String>,
    ): Boolean? {
        val sources = group.sources
        if (sources.ruleSets.isEmpty() && sources.remoteRuleSets.isEmpty()) return null
        val catalog = sources.ruleSets.mapNotNull(RuleSetCatalog::find).filter { it.kind == RuleSetKind.DOMAIN }
            .map { entry -> entry.id to files.catalogPath(entry) }
        val remote = sources.remoteRuleSets.filter { it.kind == RuleSetKind.DOMAIN }
            .map { it.url to files.remotePath(it) }
        var matched = false
        (catalog + remote).forEach { (name, path) ->
            if (path == null) {
                missing += name
            } else if (!matched && matcher.matches(path, host)) {
                matched = true
            }
        }
        return matched
    }

    private fun matches(group: RoutingGroup, kinds: List<Boolean?>): Boolean =
        if (group.matchAll) {
            // Every selector kind of an AND group must match; kinds this check cannot evaluate never do.
            group.sources.matcherCount() == kinds.count { it == true }
        } else {
            kinds.any { it == true }
        }

    private fun suffixMatches(host: String, suffix: String): Boolean = host == suffix || host.endsWith(".$suffix")
}

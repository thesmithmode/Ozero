package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyTunProxyTarget
import ru.ozero.desktop.engines.singbox.SingboxPolicyTunConfig
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore
import ru.ozero.desktop.vpn.routing.DesktopRoutingProxyTarget
import ru.ozero.desktop.vpn.routing.RoutingRuleSetFiles
import ru.ozero.shared.routingui.RoutingPresets
import ru.ozero.shared.routingui.RuleSetCatalog
import ru.ozero.shared.routingui.RuleSetEntry

/** Checks a fresh Linux profile against the installed package without starting a tunnel. */
internal object DesktopLinuxFirstLaunchSmoke {
    fun run() {
        check(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val directory = Files.createTempDirectory("ozero-first-launch-")
        withTemporaryProfile(directory) {
            BundledSingboxRuntime.extract().use { runtime ->
                verify(directory, Path.of(DesktopRuleSetStore.LINUX_BUNDLED_DIRECTORY)) { config, log ->
                    checkConfig(runtime.executable, config, log)
                }
            }
        }
        println("OZERO_LINUX_FIRST_LAUNCH_OK")
    }

    internal fun withTemporaryProfile(directory: Path, exercise: () -> Unit) {
        withSmokeCleanup(
            { check(directory.toFile().deleteRecursively()) { "Could not remove temporary profile" } },
            exercise = exercise,
        )
    }

    internal fun verify(directory: Path, bundled: Path, checkConfig: (Path, Path) -> Int) {
        val policyFile = directory.resolve("routing.json")
        val cache = directory.resolve("ozero/rulesets")
        val policy = DesktopRoutingPolicyStore(policyFile).loadConfig("Linux")
        check(!Files.exists(policyFile) && !Files.exists(cache))
        check(policy == RoutingPresets.russia()) { "A fresh Linux profile must use the Russia preset" }

        val files = DesktopRuleSetStore(cache, bundled)
        val required = policy.enabledGroups.flatMap { it.sources.ruleSets }.distinct().map { id ->
            checkNotNull(RuleSetCatalog.find(id)).also { entry ->
                check(entry.bundled) { "A fresh Linux profile requires an unbundled list: ${entry.id}" }
                check(files.catalogPath(entry) == bundled.resolve(entry.fileName).toString()) {
                    "Installed rule-set is unavailable: ${entry.id}"
                }
            }
        }
        check(required.isNotEmpty())
        fun build(ruleSets: RoutingRuleSetFiles): String =
            ProxyEngineSession("127.0.0.1", 1081) {}.use { session ->
                DesktopRoutingProxyTarget.fromRunningSession(session, "singbox", listOf("192.0.2.1")).use { proxy ->
                    SingboxPolicyTunConfig.build(policy, DesktopPolicyTunProxyTarget(proxy), ruleSetFiles = ruleSets)
                }
            }

        val config = build(files)
        val definitions = JSONObject(config).getJSONObject("route").getJSONArray("rule_set")
        val paths = (0 until definitions.length()).associate { index ->
            val definition = definitions.getJSONObject(index)
            definition.getString("tag") to definition.getString("path")
        }
        required.forEach { entry ->
            check(paths[entry.tag] == files.catalogPath(entry)) { "Rule-set missing from config: ${entry.id}" }
        }

        val configFile = directory.resolve("config.json")
        val log = directory.resolve("check.log")
        Files.writeString(configFile, config)
        val valid = checkConfig(configFile, log)
        check(valid == 0) { "Installed sing-box rejected the fresh profile: ${diagnostic(log)}" }

        // Substitute one isolated copy. The installed files are never modified.
        val selected = required.first()
        val isolated = directory.resolve("isolated")
        Files.createDirectory(isolated)
        val shadow = DesktopRuleSetStore(directory.resolve("shadow/ozero/rulesets"), isolated)
        val damagedFiles = object : RoutingRuleSetFiles by files {
            override fun catalogPath(entry: RuleSetEntry): String? =
                if (entry.id == selected.id) shadow.catalogPath(entry) else files.catalogPath(entry)
        }
        expectUnavailable { build(damagedFiles) }
        val damaged = isolated.resolve(selected.fileName)
        Files.write(damaged, byteArrayOf(0, 1, 2))
        expectUnavailable { build(damagedFiles) }

        // A plausible header must also be rejected by the real decoder.
        Files.write(damaged, byteArrayOf('S'.code.toByte(), 'R'.code.toByte(), 'S'.code.toByte(), 0))
        Files.writeString(configFile, build(damagedFiles))
        val invalid = checkConfig(configFile, log)
        check(invalid != 0 && diagnostic(log).contains("rule-set", ignoreCase = true)) {
            "Installed sing-box did not reject the damaged rule-set: ${diagnostic(log)}"
        }
        check(!Files.exists(policyFile) && !Files.exists(cache))
    }

    internal fun expectUnavailable(build: () -> String) {
        val failure = runCatching(build).exceptionOrNull()
        check(
            failure is IllegalArgumentException &&
                failure.message == "An enabled routing group requires unavailable rule-sets",
        ) {
            "Missing or damaged rule-set did not prevent policy compilation"
        }
    }

    private fun checkConfig(executable: Path, config: Path, log: Path): Int {
        val process = ProcessBuilder(executable.toString(), "check", "-c", config.toString())
            .directory(config.parent.toFile())
            .apply { environment()["LD_LIBRARY_PATH"] = executable.parent.toString() }
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start()
        try {
            check(process.waitFor(45, TimeUnit.SECONDS)) { "sing-box check timed out" }
            return process.exitValue()
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                process.waitFor(5, TimeUnit.SECONDS)
            }
        }
    }

    internal fun diagnostic(log: Path): String = Files.newInputStream(log).use {
        DesktopLogStore.sanitizeForDisplay(it.readNBytes(4096).toString(Charsets.UTF_8))
    }
}

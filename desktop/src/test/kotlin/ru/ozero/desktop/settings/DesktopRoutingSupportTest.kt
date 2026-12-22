package ru.ozero.desktop.settings

import java.nio.file.Path
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore
import ru.ozero.desktop.vpn.routing.RoutingCheckResult
import ru.ozero.desktop.vpn.routing.RoutingRuleSetFiles
import ru.ozero.desktop.vpn.routing.RuleSetFetcher
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

class DesktopRoutingSupportTest {
    @TempDir
    lateinit var root: Path

    private val config = RoutingConfig(
        groups = listOf(
            RoutingGroup(
                "p",
                "Процесс",
                true,
                RoutingGroupAction.Direct,
                RoutingGroupSources(processNames = listOf("curl", "app.exe")),
            ),
            RoutingGroup(
                "d",
                "Домен",
                true,
                RoutingGroupAction.Block,
                RoutingGroupSources(domainSuffixes = listOf("ads.example")),
            ),
        ),
    )

    @Test
    fun `values with a separator, an exe suffix or no dot are processes and the rest are domains`() {
        assertTrue(DesktopRoutingValueChecker.isProcess("curl"))
        assertTrue(DesktopRoutingValueChecker.isProcess("/usr/bin/curl"))
        assertTrue(DesktopRoutingValueChecker.isProcess("C:\\x\\a.b"))
        assertTrue(DesktopRoutingValueChecker.isProcess("App.EXE"))
        assertFalse(DesktopRoutingValueChecker.isProcess("ads.example"))
        var matcherRuns = 0
        val checker = DesktopRoutingValueChecker(ru.ozero.shared.routing.RoutingRuleSetFiles.None) { block ->
            matcherRuns++
            block { _, _ -> false }
        }
        assertEquals("p", checker.check(config, " curl ").group?.id)
        assertEquals("p", checker.check(config, "app.exe").group?.id)
        assertEquals(0, matcherRuns, "process checks never start sing-box")
        val domain: RoutingCheckResult = checker.check(config, "x.ads.example")
        assertEquals("d", domain.group?.id)
        assertEquals(1, matcherRuns)
    }

    @Test
    fun `scheduler downloads only when a day passed and a config is readable`() {
        var now = Instant.parse("2026-12-14T10:00:00Z")
        val fetched = mutableListOf<String>()
        val store =
            DesktopRuleSetStore(
                root.resolve("ozero/rulesets"), null,
                RuleSetFetcher { url, _ ->
                    fetched += url
                    throw java.io.IOException("offline")
                }
            ) { now }
        assertNull(DesktopRuleSetScheduler.runIfDue(store) { null })
        assertTrue(fetched.isEmpty())
        val report = DesktopRuleSetScheduler.runIfDue(store) { RoutingConfig() }
        assertTrue(report!!.updated.isEmpty())
        assertTrue(report.failed.isNotEmpty())
        assertEquals(60L * 60 * 1000, DesktopRuleSetScheduler.CHECK_INTERVAL_MILLIS)
        now = now.plusSeconds(60)
        assertTrue(store.isUpdateDue(), "a failed refresh is retried on the next check")
    }

    @Test
    fun `running processes are distinct absolute programs sorted by name`() {
        val zsh = root.resolve("usr/bin/zsh").toString()
        val bash = root.resolve("usr/bin/Bash").toString()
        val otherZsh = root.resolve("opt/a/zsh").toString()
        val listed = DesktopRunningProcesses.from(
            sequenceOf(zsh, "relative/bin", "", bash, zsh, otherZsh, root.root.toString()),
        )
        assertEquals(
            listOf(
                DesktopRunningProcess("Bash", bash),
                DesktopRunningProcess("zsh", otherZsh),
                DesktopRunningProcess("zsh", zsh),
            ),
            listed,
        )
        val java = ProcessHandle.current().info().command().orElse(null)
        if (java != null) assertTrue(DesktopRunningProcesses.list().any { it.path == Path.of(java).toString() })
    }
}

package ru.ozero.app.vpn.routing

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetKind
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidRuleSetDirectoryRaceTest {
    @TempDir
    lateinit var directory: File

    private val remote = RemoteRuleSet("example", "https://example.org/rules.srs", RuleSetKind.DOMAIN)
    private val config = RoutingConfig(
        groups = listOf(
            RoutingGroup(
                "rules",
                "Rules",
                true,
                RoutingGroupAction.Block,
                RoutingGroupSources(remoteRuleSets = listOf(remote)),
            ),
        ),
    )

    @Test
    fun `cache directory replaced by a symlink during preparation is rejected before fetching`() = runTest {
        val original = File(directory, "cache").apply { mkdir() }
        val moved = File(directory, "original-cache")
        val foreign = File(directory, "foreign").apply { mkdir() }
        val sentinel = File(foreign, "keep.txt").apply { writeText("unchanged") }
        var swapped = false
        val racingDirectory = object : File(original.path) {
            override fun isDirectory(): Boolean {
                if (!swapped) {
                    swapped = true
                    Files.move(original.toPath(), moved.toPath())
                    Files.createSymbolicLink(original.toPath(), foreign.toPath())
                }
                return true
            }
        }
        var fetched = false
        val store = AndroidRuleSetStore(racingDirectory) { _, _, _ -> fetched = true }
        try {
            assertFailsWith<IllegalStateException> { store.prepare(config) }
            assertTrue(swapped)
            assertFalse(fetched)
            assertEquals("unchanged", sentinel.readText())
            assertEquals(listOf("keep.txt"), foreign.list()!!.toList())
        } finally {
            Files.deleteIfExists(original.toPath())
        }
    }
}

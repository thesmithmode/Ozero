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
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidRuleSetBoundaryTest {
    @TempDir
    lateinit var directory: File

    private val remote = RemoteRuleSet("example", "https://example.org/rules.srs", RuleSetKind.DOMAIN)
    private val policy = RoutingConfig(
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
    fun `a vanished download cannot be timestamped or published`() = runTest {
        var downloaded: File? = null
        val store = AndroidRuleSetStore(
            directory,
            nowMillis = {
                assertTrue(checkNotNull(downloaded).delete())
                1_800_000_000_000L
            },
            fetch = { _, file, _ ->
                downloaded = file
                file.writeBytes(testRuleSetBytes())
            },
        )

        assertFailsWith<IllegalStateException> { store.prepare(policy) }
        assertNull(store.remotePath(remote))
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test
    fun `a directory replaced after validation cannot publish into its target`() = runTest {
        val cache = File(directory, "cache")
        val moved = File(directory, "moved")
        val store = AndroidRuleSetStore(
            cache,
            nowMillis = {
                assertTrue(cache.renameTo(moved))
                Files.createSymbolicLink(cache.toPath(), moved.toPath())
                1_800_000_000_000L
            },
            fetch = { _, file, _ -> file.writeBytes(testRuleSetBytes()) },
        )

        assertFailsWith<IllegalStateException> { store.prepare(policy) }
        assertNull(store.remotePath(remote))
        assertFalse(moved.listFiles()!!.any { it.extension == "srs" })
    }

    @Test
    fun `logical rule depth accepts the limit and rejects deeper rules`() {
        val file = File(directory, "nested.srs")
        val cache = RuleSetValidationCache()
        for ((depth, accepted) in listOf(63 to true, 64 to true, 65 to false)) {
            val prefix = ByteArray(depth * 3) { index -> byteArrayOf(1, 0, 1)[index % 3] }
            val payload = byteArrayOf(1) + prefix + testDefaultRuleBytes() + ByteArray(depth)
            file.writeBytes(testRuleSetBytes(4, payload))
            assertEquals(accepted, isValidRuleSet(file), "depth=$depth")
            assertEquals(accepted, cache.isValid(file), "depth=$depth")
        }
        val invalidInvert = byteArrayOf(1, 1, 0, 1) + testDefaultRuleBytes() + byteArrayOf(2)
        file.writeBytes(testRuleSetBytes(4, invalidInvert))
        assertFalse(isValidRuleSet(file))
        assertFalse(cache.isValid(file))
    }
}

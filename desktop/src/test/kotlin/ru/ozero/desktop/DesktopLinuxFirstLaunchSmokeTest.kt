package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.shared.routingui.RoutingPresets
import ru.ozero.shared.routingui.RuleSetCatalog

// The Russia preset uses Direct routing, which the Windows kill switch rejects.
@EnabledOnOs(OS.LINUX)
class DesktopLinuxFirstLaunchSmokeTest {
    @TempDir
    lateinit var root: Path

    private fun packaged(): Path {
        val directory = Files.createDirectory(root.resolve("package"))
        RuleSetCatalog.bundled.forEach { Files.writeString(directory.resolve(it.fileName), "SRSfixture") }
        return directory
    }

    @Test
    fun `fresh policy checks valid and damaged isolated configurations`() {
        val bundled = packaged()
        val work = Files.createDirectory(root.resolve("work"))
        var calls = 0
        DesktopLinuxFirstLaunchSmoke.verify(work, bundled) { config, log ->
            val definitions = JSONObject(Files.readString(config)).getJSONObject("route").getJSONArray("rule_set")
            val paths = (0 until definitions.length()).map { Path.of(definitions.getJSONObject(it).getString("path")) }
            assertTrue(paths.isNotEmpty())
            calls++
            if (calls == 1) {
                assertTrue(paths.all { it.startsWith(bundled) })
                Files.writeString(log, "")
                0
            } else {
                val damaged = paths.single { it.startsWith(work) }
                assertEquals(4L, Files.size(damaged))
                Files.writeString(log, "decode rule-set failed")
                1
            }
        }
        assertEquals(2, calls)
        assertFalse(Files.exists(work.resolve("routing.json")))
        assertFalse(Files.exists(work.resolve("ozero/rulesets")))
        assertTrue(Files.list(bundled).use { paths -> paths.allMatch { Files.readString(it) == "SRSfixture" } })
    }

    @Test
    fun `engine must reject both invalid configurations for the smoke to pass`() {
        val bundled = packaged()
        val first = Files.createDirectory(root.resolve("first"))
        assertThrows(IllegalStateException::class.java) {
            DesktopLinuxFirstLaunchSmoke.verify(first, bundled) { _, log ->
                Files.writeString(log, "invalid config")
                1
            }
        }
        val second = Files.createDirectory(root.resolve("second"))
        assertThrows(IllegalStateException::class.java) {
            DesktopLinuxFirstLaunchSmoke.verify(second, bundled) { _, log ->
                Files.writeString(log, "unexpected")
                0
            }
        }
    }

    @Test
    fun `damaged ruleset requires a relevant decoder error`() {
        val bundled = packaged()
        val work = Files.createDirectory(root.resolve("unrelated-error"))
        var calls = 0
        assertThrows(IllegalStateException::class.java) {
            DesktopLinuxFirstLaunchSmoke.verify(work, bundled) { _, log ->
                calls++
                Files.writeString(log, "unrelated decoder error")
                if (calls == 1) 0 else 1
            }
        }
        assertEquals(2, calls)
    }

    @Test
    fun `damaged ruleset must fail engine validation and temporary files are removed`() {
        val bundled = packaged()
        val cases = listOf(
            Triple(0, "rule-set decode failed", false),
            Triple(1, "unrelated failure", false),
            Triple(1, "rule-set decode failed", true),
        )
        for ((status, message, accepted) in cases) {
            val work = Files.createTempDirectory(root, "first-launch-")
            var calls = 0
            val result = runCatching {
                DesktopLinuxFirstLaunchSmoke.withTemporaryProfile(work) {
                    DesktopLinuxFirstLaunchSmoke.verify(work, bundled) { config, log ->
                        calls++
                        val definitions = JSONObject(Files.readString(config))
                            .getJSONObject("route").getJSONArray("rule_set")
                        val paths = (0 until definitions.length()).map {
                            Path.of(definitions.getJSONObject(it).getString("path"))
                        }
                        if (calls == 1) {
                            assertTrue(paths.all { it.startsWith(bundled) })
                            Files.writeString(log, "")
                            0
                        } else {
                            val damaged = paths.single { it.startsWith(work) }
                            assertTrue(Files.readAllBytes(damaged).contentEquals(byteArrayOf(83, 82, 83, 0)))
                            Files.writeString(log, message)
                            status
                        }
                    }
                }
            }
            assertEquals(accepted, result.isSuccess)
            if (!accepted) {
                assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("did not reject"))
            }
            assertEquals(2, calls)
            assertFalse(Files.exists(work))
            assertTrue(Files.list(bundled).use { paths -> paths.allMatch { Files.readString(it) == "SRSfixture" } })
        }
    }

    @Test
    fun `existing profile is not treated as a fresh launch`() {
        val bundled = packaged()
        val work = Files.createDirectory(root.resolve("existing"))
        DesktopRoutingPolicyStore(work.resolve("routing.json")).saveConfig(RoutingPresets.russia())
        assertThrows(IllegalStateException::class.java) {
            DesktopLinuxFirstLaunchSmoke.verify(work, bundled) { _, _ -> error("must not check an existing profile") }
        }
    }

    @Test
    fun `unavailable check rejects success and unrelated exceptions`() {
        DesktopLinuxFirstLaunchSmoke.expectUnavailable {
            throw IllegalArgumentException("An enabled routing group requires unavailable rule-sets")
        }
        assertThrows(IllegalStateException::class.java) {
            DesktopLinuxFirstLaunchSmoke.expectUnavailable { "{}" }
        }
        assertThrows(IllegalStateException::class.java) {
            DesktopLinuxFirstLaunchSmoke.expectUnavailable { throw IllegalArgumentException("other") }
        }
    }

    @Test
    fun `diagnostic reads a bounded sanitized prefix`() {
        val log = Files.writeString(root.resolve("check.log"), "x".repeat(8192))
        assertTrue(DesktopLinuxFirstLaunchSmoke.diagnostic(log).length <= 4096)
    }

    @Test
    fun `missing bundled rule set fails before invoking the engine`() {
        val bundled = packaged()
        val requiredId = RoutingPresets.russia().enabledGroups.flatMap { it.sources.ruleSets }.first()
        val required = checkNotNull(RuleSetCatalog.find(requiredId))
        Files.delete(bundled.resolve(required.fileName))
        val work = Files.createDirectory(root.resolve("missing"))
        var calls = 0
        val failure = assertThrows(IllegalStateException::class.java) {
            DesktopLinuxFirstLaunchSmoke.verify(work, bundled) { _, _ ->
                calls++
                0
            }
        }
        assertTrue(failure.message.orEmpty().contains("Installed rule-set is unavailable"))
        assertEquals(0, calls)
        assertFalse(Files.exists(work.resolve("routing.json")))
        assertFalse(Files.exists(work.resolve("ozero/rulesets")))
    }

    @Test
    fun `engine invocation failure preserves the cause and installed files`() {
        val bundled = packaged()
        val work = Files.createDirectory(root.resolve("engine-failure"))
        val failure = IllegalArgumentException("engine unavailable")
        val actual = assertThrows(IllegalArgumentException::class.java) {
            DesktopLinuxFirstLaunchSmoke.verify(work, bundled) { _, _ -> throw failure }
        }
        assertSame(failure, actual)
        assertFalse(Files.exists(work.resolve("routing.json")))
        assertFalse(Files.exists(work.resolve("ozero/rulesets")))
        assertTrue(Files.list(bundled).use { paths -> paths.allMatch { Files.readString(it) == "SRSfixture" } })
    }
}

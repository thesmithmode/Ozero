package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.api.Test

@EnabledOnOs(OS.LINUX)
class DesktopPendingAutoStartDisableReceiptTest {
    @TempDir
    lateinit var root: Path

    @ParameterizedTest
    @ValueSource(strings = ["exact", "absent", "changed-content", "identical-replacement", "unmanaged"])
    fun `interrupted user disable retries only its exact owned entry`(scenario: String) {
        val f = fixture()
        val receipt = checkNotNull(f.manager.captureXdgDisableReceipt())
        f.store.save(f.initial.copy(autoConnect = false), onboardingPending = false, pendingDisable = receipt)
        f.store.pendingAutoStartDisable.confirmDurable(receipt)
        val original = Files.readAllBytes(f.entry)
        when (scenario) {
            "absent" -> Files.delete(f.entry)
            "changed-content" -> Files.writeString(f.entry, Files.readString(f.entry) + "Comment=User edit\n")
            "identical-replacement" -> {
                val replacement = Files.createTempFile(f.entry.parent, "fixture-new-entry-", ".tmp")
                Files.write(replacement, original)
                Files.move(replacement, f.entry, StandardCopyOption.REPLACE_EXISTING)
                val other = checkNotNull(f.manager.captureXdgDisableReceipt())
                assertNotEquals(receipt.fileIdentity, other.fileIdentity)
                assertEquals(receipt.content, other.content)
            }
            "unmanaged" -> Files.writeString(f.entry, "[Desktop Entry]\nType=Application\nName=Manual\n")
        }
        val expected = if (Files.exists(f.entry)) Files.readAllBytes(f.entry) else null
        val reopened = DesktopPreferencesStore(f.preferences)
        val freshManager = manager(f.launcher, f.config)

        assertFalse(reopened.load().autoConnect)
        assertEquals(receipt, reopened.pendingAutoStartDisable.read())
        val warning = freshManager.recoverPendingXdgDisable(reopened)

        if (scenario == "exact" || scenario == "absent") {
            assertNull(warning)
            assertFalse(Files.exists(f.entry))
        } else {
            assertNotNull(warning)
            assertArrayEquals(expected, Files.readAllBytes(f.entry))
        }
        assertNull(reopened.pendingAutoStartDisable.read())
        assertFalse(reopened.load().autoConnect)
        assertNull(freshManager.recoverPendingXdgDisable(reopened))
    }

    @ParameterizedTest
    @ValueSource(strings = ["ordinary-false", "missing-file", "malformed-receipt", "true-with-receipt"])
    fun `a nonauthoritative disabled preference does not delete even an identical managed entry`(scenario: String) {
        val f = fixture()
        val original = Files.readAllBytes(f.entry)
        val receipt = checkNotNull(f.manager.captureXdgDisableReceipt())
        val disabled = f.initial.copy(autoConnect = false)
        when (scenario) {
            "ordinary-false" -> f.store.save(disabled)
            "missing-file" -> Files.delete(f.preferences)
            "malformed-receipt" -> {
                f.store.save(disabled)
                Files.writeString(
                    f.preferences,
                    Files.readString(f.preferences) + "pendingAutostartDisable=malformed\n",
                )
            }
            "true-with-receipt" -> Files.writeString(
                f.preferences,
                Files.readString(f.preferences) + "pendingAutostartDisable=${receipt.encode()}\n",
            )
        }

        val restarted = DesktopPreferencesStore(f.preferences)
        assertNull(restarted.pendingAutoStartDisable.read())
        assertNull(manager(f.launcher, f.config).recoverPendingXdgDisable(restarted))
        assertArrayEquals(original, Files.readAllBytes(f.entry))
    }

    @Test
    fun `ordinary saves preserve a real pending intent but portable export never includes it`() {
        val f = fixture()
        val receipt = checkNotNull(f.manager.captureXdgDisableReceipt())
        val disabled = f.initial.copy(autoConnect = false)
        f.store.save(disabled, onboardingPending = false, pendingDisable = receipt)
        val changed = disabled.copy(languageTag = "en")
        f.store.save(changed)
        assertEquals(receipt, f.store.pendingAutoStartDisable.read())
        assertEquals(changed, f.store.load())
        val backup = root.resolve("portable.preferences")
        f.store.exportBackup(backup)
        assertFalse(Files.readString(backup).contains("pendingAutostartDisable"))

        f.store.save(changed.copy(autoConnect = true))
        assertNull(f.store.pendingAutoStartDisable.read())
        assertTrue(Files.exists(f.entry))
    }

    @Test
    fun `restoring the previous raw preference snapshot retires the uncommitted disable intent`() {
        val f = fixture()
        val before = checkNotNull(f.store.snapshot())
        val receipt = checkNotNull(f.manager.captureXdgDisableReceipt())
        f.store.save(f.initial.copy(autoConnect = false), onboardingPending = false, pendingDisable = receipt)
        f.store.restoreSnapshot(before)

        assertArrayEquals(before, Files.readAllBytes(f.preferences))
        assertNull(f.store.pendingAutoStartDisable.read())
        assertTrue(f.store.load().autoConnect)
        assertTrue(Files.exists(f.entry))
    }

    @Test
    fun `unrelated disabled settings save cannot replace an unreadable pending receipt`() {
        val f = fixture()
        val receipt = checkNotNull(f.manager.captureXdgDisableReceipt())
        val disabled = f.initial.copy(autoConnect = false)
        f.store.save(disabled, onboardingPending = false, pendingDisable = receipt)
        val original = Files.readAllBytes(f.preferences)
        val permissions = Files.getPosixFilePermissions(f.preferences)
        val failure = try {
            Files.setPosixFilePermissions(f.preferences, emptySet())
            assumeTrue(!Files.isReadable(f.preferences), "Requires an ordinary unprivileged test user")
            assertThrows(AccessDeniedException::class.java) { Files.readAllBytes(f.preferences) }
            runCatching { f.store.save(disabled.copy(languageTag = "en")) }.exceptionOrNull()
        } finally {
            Files.setPosixFilePermissions(f.preferences, permissions)
        }

        assertEquals(receipt, f.store.pendingAutoStartDisable.read())
        assertArrayEquals(original, Files.readAllBytes(f.preferences))
        assertTrue(failure is IOException)
        assertTrue(Files.exists(f.entry))
    }

    @Test
    fun `ordinary first start and malformed syntax saves retain existing repair semantics`() {
        val f = fixture()
        val disabled = f.initial.copy(autoConnect = false)
        Files.delete(f.preferences)
        f.store.save(disabled)
        assertNull(f.store.pendingAutoStartDisable.read())
        Files.writeString(f.preferences, "autoConnect=false\ninvalid=\\u00ZZ\n")
        f.store.save(disabled.copy(languageTag = "en"))
        assertEquals(disabled.copy(languageTag = "en"), f.store.load())
        assertNull(f.store.pendingAutoStartDisable.read())
        assertTrue(Files.exists(f.entry))
    }

    @Test
    fun `non Linux and enabled preference saves do not read Linux pending metadata`() {
        var reads = 0
        val receiptStore = DesktopAutoStartDisableReceiptStore(
            directory = root,
            autoConnectKey = "autoConnect",
            readProperties = {
                reads++
                throw IOException("Synthetic unavailable local preferences")
            },
            writeProperties = { error("Unexpected local write") },
        )
        assertNull(receiptStore.preserveForSave(autoConnect = false, osName = "Windows 11"))
        assertNull(receiptStore.preserveForSave(autoConnect = true, osName = "Linux"))
        assertEquals(0, reads)
    }

    @Test
    fun `abrupt child halt after durable user intent is recovered from a fresh store`() {
        val f = fixture()
        val original = Files.readAllBytes(f.entry)
        runPendingXdgDisableCrashChild(f.launcher, f.config, f.preferences)
        val reopened = DesktopPreferencesStore(f.preferences)
        assertFalse(reopened.load().autoConnect)
        assertNotNull(reopened.pendingAutoStartDisable.read())
        assertArrayEquals(original, Files.readAllBytes(f.entry))
        assertNull(manager(f.launcher, f.config).recoverPendingXdgDisable(reopened))
        assertFalse(Files.exists(f.entry))
        assertNull(reopened.pendingAutoStartDisable.read())
    }

    private fun fixture(): Fixture {
        val launcher = Files.createDirectories(root.resolve("bin")).resolve("Ozero")
        Files.writeString(launcher, "Synthetic launcher; never executed")
        check(launcher.toFile().setExecutable(true, true))
        val config = Files.createDirectories(root.resolve("config"))
        val manager = manager(launcher, config)
        val preferences = config.resolve("preferences.properties")
        val store = DesktopPreferencesStore(preferences)
        val initial = DesktopUserPreferences(autoConnect = true, manualEngineId = "SINGBOX")
        store.save(initial)
        manager.enable()
        return Fixture(launcher, config, manager.xdgDesktopEntryPath(), preferences, store, manager, initial)
    }

    private fun manager(launcher: Path, config: Path): DesktopAutoStartManager =
        DesktopAutoStartManager("Linux", { launcher }, { config })

    private data class Fixture(
        val launcher: Path,
        val config: Path,
        val entry: Path,
        val preferences: Path,
        val store: DesktopPreferencesStore,
        val manager: DesktopAutoStartManager,
        val initial: DesktopUserPreferences,
    )
}

/** Separate JVM only for the explicit user-intent persistence boundary in a synthetic directory. */
internal object PendingXdgDisableCrashChild {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 3)
        val launcher = Path.of(args[0])
        val config = Path.of(args[1])
        val manager = DesktopAutoStartManager("Linux", { launcher }, { config })
        val store = DesktopPreferencesStore(Path.of(args[2]))
        val receipt = checkNotNull(manager.captureXdgDisableReceipt())
        store.save(store.load().copy(autoConnect = false), onboardingPending = false, pendingDisable = receipt)
        store.pendingAutoStartDisable.confirmDurable(receipt)
        Runtime.getRuntime().halt(73)
    }
}

internal fun runPendingXdgDisableCrashChild(launcher: Path, config: Path, preferences: Path) {
    val java = Path.of(System.getProperty("java.home"), "bin", "java")
    val child = ProcessBuilder(
        java.toString(),
        "-cp",
        System.getProperty("java.class.path"),
        PendingXdgDisableCrashChild::class.java.name,
        launcher.toString(),
        config.toString(),
        preferences.toString(),
    ).redirectErrorStream(true).start()
    try {
        assertTrue(child.waitFor(20, TimeUnit.SECONDS), "The isolated child did not reach its halt")
        assertEquals(73, child.exitValue(), child.inputStream.bufferedReader().readText())
    } finally {
        if (child.isAlive) child.destroyForcibly()
    }
}

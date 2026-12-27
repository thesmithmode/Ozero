package ru.ozero.desktop

import java.io.File
import java.io.IOException
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.urnetwork.UrnetworkDataProtector
import ru.ozero.desktop.settings.DesktopBackupRollbackException
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopProtectedStoreCodec
import ru.ozero.desktop.settings.DesktopSingboxProfileStore
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopWarpProfileStore

@ResourceLock(Resources.SYSTEM_PROPERTIES)
internal class DesktopBackupRecoveryJournalTest {
    @TempDir
    lateinit var home: Path

    private class InterruptedProcess : Error()

    @Test
    fun `unchanged protected local selection only saves preferences`() {
        withIsolatedHome {
            val protector = object : UrnetworkDataProtector {
                override fun protect(value: ByteArray) = value.reversedArray()
                override fun unprotect(value: ByteArray) = value.reversedArray()
            }
            val store = DesktopSingboxProfileStore(codec = DesktopProtectedStoreCodec(protector))
            val preferences = DesktopPreferencesStore()
            val local = SingboxDesktopProfile.parse(cachedSource("Local").profiles.first().profileJson)
            store.save(local)
            val original = Files.readAllBytes(DesktopPaths.current.singboxProfile())
            var saved = false
            persistDesktopSingboxSelection(store, preferences, local) {
                assertFalse(Files.exists(DesktopPaths.current.backupRollbackJournal()))
                saved = true
            }
            assertTrue(saved)
            assertArrayEquals(original, Files.readAllBytes(DesktopPaths.current.singboxProfile()))
        }
    }

    @Test
    fun `restart restores complete original selection and catalog after interrupted replacement`() {
        withIsolatedHome {
            val preferences = DesktopPreferencesStore()
            val subscriptions = DesktopSubscriptionStore()
            val warp = DesktopWarpProfileStore()
            val originalGroup = cachedSource("Original")
            val newGroup = cachedSource("Replacement")
            val original = DesktopUserPreferences(
                lastEngineId = "singbox", selectedServerId = "sb-${originalGroup.profiles.first().id}",
            )
            subscriptions.save(listOf(originalGroup))
            preferences.save(original)
            warp.save(listOf(localWarpSlot("Original WARP")))
            val originalWarp = checkNotNull(warp.snapshot())
            assertThrows(InterruptedProcess::class.java) {
                DesktopBackupStoreTransaction.runDurable {
                    replace(DesktopBackupStoreKey.WARP, warp::snapshot, warp::restore) { warp.save(emptyList()) }
                    replace(DesktopBackupStoreKey.SUBSCRIPTIONS, subscriptions::snapshot, subscriptions::restore) {
                        subscriptions.save(listOf(newGroup))
                        throw InterruptedProcess()
                    }
                    replace(DesktopBackupStoreKey.PREFERENCES, preferences::snapshot, preferences::restoreSnapshot) {
                        error("Preferences were never reached")
                    }
                }
            }
            assertEquals(listOf(newGroup), subscriptions.load())
            assertEquals(original, preferences.load())
            assertEquals(emptyList<Any>(), warp.load())
            assertTrue(Files.exists(DesktopPaths.current.backupRollbackJournal()))
            DesktopBackupRecoveryJournal().recoverIfPresent()
            assertEquals(original, preferences.load())
            assertEquals(listOf(originalGroup), subscriptions.load())
            assertArrayEquals(originalWarp, warp.snapshot())
            assertFalse(Files.exists(DesktopPaths.current.backupRollbackJournal()))
            DesktopBackupRecoveryJournal().recoverIfPresent()
        }
    }

    @Test
    fun `interrupted local to cached selection restores local bytes and old selection before next startup`() {
        withIsolatedHome {
            val preferences = DesktopPreferencesStore()
            val store = DesktopSingboxProfileStore()
            val local = SingboxDesktopProfile.parse(cachedSource("Local").profiles.first().profileJson)
            val original =
                DesktopUserPreferences(lastEngineId = "singbox", selectedServerId = local.desktopSelectionId())
            store.save(local)
            preferences.save(original)
            val journal = DesktopPaths.current.backupRollbackJournal()
            assertThrows(InterruptedProcess::class.java) {
                persistDesktopSingboxSelection(store, preferences, null) {
                    assertEquals(null, store.load())
                    assertTrue(Files.exists(journal))
                    throw InterruptedProcess()
                }
            }
            assertEquals(original, preferences.load())
            assertEquals(null, store.load())
            DesktopBackupRecoveryJournal().recoverIfPresent()
            assertEquals(local.sourceJson, store.load()?.sourceJson)
            assertEquals(original, preferences.load())
            val auto = original.copy(singboxSelectionId = "sb-auto", singboxAutoSelect = true)
            persistDesktopSingboxSelection(store, preferences, null) { preferences.save(auto) }
            assertEquals(null, store.load())
            assertEquals(auto, preferences.load())
            val cached = auto.copy(singboxSelectionId = "sb-cache", singboxAutoSelect = false)
            persistDesktopSingboxSelection(store, preferences, null) {
                assertFalse(Files.exists(journal)) // no multi-store write for cached-to-cached.
                preferences.save(cached)
            }
            assertEquals(cached, preferences.load())
            assertFalse(Files.exists(journal))
        }
    }

    @Test
    fun `rollback journal remains private and survives failed startup recovery until all originals are restored`() {
        val journal = home.resolve("backup-rollback.bin")
        val first = home.resolve("first")
        val second = home.resolve("second")
        Files.writeString(first, "old")
        val known = mapOf(DesktopBackupStoreKey.ROUTING to first, DesktopBackupStoreKey.WARP to second)
        fun restore(key: DesktopBackupStoreKey, bytes: ByteArray?) {
            val target = known.getValue(key)
            if (bytes == null) Files.deleteIfExists(target) else Files.write(target, bytes)
        }
        assertThrows(InterruptedProcess::class.java) {
            DesktopBackupStoreTransaction.runDurable(DesktopBackupRecoveryJournal(journal, ::restore)) {
                replace(DesktopBackupStoreKey.ROUTING, {
                    Files.readAllBytes(first)
                }, { restore(DesktopBackupStoreKey.ROUTING, it) }) {
                    Files.writeString(first, "new")
                }
                replace(DesktopBackupStoreKey.WARP, { null }, { restore(DesktopBackupStoreKey.WARP, it) }) {
                    Files.writeString(second, "created")
                    throw InterruptedProcess()
                }
            }
        }
        if ("posix" in journal.fileSystem.supportedFileAttributeViews()) {
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(journal),
            )
        }
        assertThrows(DesktopBackupRollbackException::class.java) {
            DesktopBackupRecoveryJournal(journal) { key, bytes ->
                if (key == DesktopBackupStoreKey.ROUTING) throw IOException("blocked")
                restore(key, bytes)
            }.recoverIfPresent()
        }
        assertTrue(Files.exists(journal))
        assertFalse(Files.exists(second))
        DesktopBackupRecoveryJournal(journal, ::restore).recoverIfPresent()
        assertEquals("old", Files.readString(first))
        assertFalse(Files.exists(second))
        assertFalse(Files.exists(journal))
    }

    @Test
    fun `corruption cannot trigger writes to arbitrary destinations or discard rollback evidence`() {
        val journal = home.resolve("backup-rollback.bin")
        val original = byteArrayOf(1, 2, 3)
        val restore = DesktopBackupRecoveryJournal(journal) { _, _ -> error("Corrupt journal must not write") }
        restore.record(listOf(DesktopBackupRecoveryJournal.Snapshot(DesktopBackupStoreKey.WARP, original)))
        val damaged = Files.readAllBytes(journal)
        damaged[damaged.lastIndex] = (damaged.last().toInt() xor 1).toByte()
        Files.write(journal, damaged)
        assertThrows(IOException::class.java) { restore.recoverIfPresent() }
        assertArrayEquals(damaged, Files.readAllBytes(journal))
    }

    @Test
    fun `actual halted process recovers original backup stores in a fresh JVM`() {
        verifyAbruptRecovery(
            DesktopBackupInterruptedRestoreProbe::class.java,
            "OZERO_BACKUP_ABRUPT_PROCESS_RECOVERY_OK",
        )
    }

    @Test
    fun `actual halted process recovers old local selection in a fresh JVM`() {
        verifyAbruptRecovery(
            DesktopSingboxInterruptedSelectionProbe::class.java,
            "OZERO_SINGBOX_SELECTION_ABRUPT_PROCESS_RECOVERY_OK",
        )
    }

    private fun verifyAbruptRecovery(probe: Class<*>, marker: String) {
        val isolated = Files.createDirectory(home.resolve("child-home"))
        val interrupted = runProbe(probe, "interrupt", isolated)
        assertEquals(73, interrupted.first, interrupted.second)
        val recovered = runProbe(probe, "recover", isolated)
        assertEquals(0, recovered.first, recovered.second)
        assertTrue(recovered.second.lineSequence().any { it == marker }, recovered.second)
    }

    private fun runProbe(probe: Class<*>, phase: String, isolated: Path): Pair<Int, String> {
        val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
        val java = Path.of(System.getProperty("java.home"), "bin", if (windows) "java.exe" else "java")
        val classpath = childClasspath(probe)
        val log = home.resolve("$phase.log")
        val builder = ProcessBuilder(
            java.toString(), "-Duser.home=$isolated", "-cp", classpath, probe.name, phase, isolated.toString(),
        ).redirectErrorStream(true).redirectOutput(log.toFile())
        val environment = builder.environment()
        listOf(
            "APPDATA", "LOCALAPPDATA", "XDG_CONFIG_HOME", "XDG_STATE_HOME", "XDG_CACHE_HOME",
            "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "CLASSPATH",
        ).forEach(environment::remove)
        val process = builder.start()
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Recovery child $phase did not exit")
            return process.exitValue() to Files.readString(log)
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                check(process.waitFor(5, TimeUnit.SECONDS))
            }
        }
    }

    private fun childClasspath(probe: Class<*>): String {
        val paths = System.getProperty("java.class.path").split(File.pathSeparator).toMutableSet()
        generateSequence(probe.classLoader) { it.parent }.filterIsInstance<URLClassLoader>().forEach { loader ->
            loader.urLs.filter { it.protocol == "file" }.mapTo(paths) { Path.of(it.toURI()).toString() }
        }
        listOf(probe, DesktopBackupRecoveryJournal::class.java).mapNotNull { it.protectionDomain.codeSource?.location }
            .filter { it.protocol == "file" }.mapTo(paths) { Path.of(it.toURI()).toString() }
        return paths.filter(String::isNotEmpty).joinToString(File.pathSeparator)
    }

    private fun withIsolatedHome(block: () -> Unit) {
        val previous = System.getProperty("user.home")
        System.setProperty("user.home", home.toString())
        try {
            check(DesktopPaths.current.backupRollbackJournal().startsWith(home))
            block()
        } finally {
            System.setProperty("user.home", previous)
        }
    }
}

/** Used by a separate JVM process smoke; only synthetic data under a caller-supplied temporary home. */
internal object DesktopBackupInterruptedRestoreProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 2)
        val home = Path.of(args[1]).toAbsolutePath().normalize()
        check(Files.isDirectory(home))
        System.setProperty("user.home", home.toString())
        check(DesktopPaths.current.backupRollbackJournal().startsWith(home))
        val preferences = DesktopPreferencesStore()
        val subscriptions = DesktopSubscriptionStore()
        val warp = DesktopWarpProfileStore()
        if (args[0] == "interrupt") {
            val original = cachedSource("Generation A")
            subscriptions.save(listOf(original))
            preferences.save(
                DesktopUserPreferences(
                    lastEngineId = "singbox",
                    selectedServerId = "sb-${original.profiles.first().id}",
                ),
            )
            warp.save(listOf(localWarpSlot("Original WARP")))
            Files.write(home.resolve("original-preferences"), checkNotNull(preferences.snapshot()))
            Files.write(home.resolve("original-subscriptions"), checkNotNull(subscriptions.snapshot()))
            Files.write(home.resolve("original-warp"), checkNotNull(warp.snapshot()))
            val replacement = cachedSource("Generation B")
            DesktopBackupStoreTransaction.runDurable {
                replace(DesktopBackupStoreKey.WARP, warp::snapshot, warp::restore) { warp.save(emptyList()) }
                replace(DesktopBackupStoreKey.SUBSCRIPTIONS, subscriptions::snapshot, subscriptions::restore) {
                    subscriptions.save(listOf(replacement))
                    check(Files.exists(DesktopPaths.current.backupRollbackJournal()))
                    check(subscriptions.load().single().name == "Generation B" && warp.load().isEmpty())
                    Runtime.getRuntime().halt(73)
                }
            }
            error("Process did not halt")
        }
        check(args[0] == "recover")
        check(subscriptions.load().single().name == "Generation B")
        check(warp.load().isEmpty())
        check(Files.exists(DesktopPaths.current.backupRollbackJournal()))
        DesktopBackupRecoveryJournal().recoverIfPresent()
        val original = subscriptions.load().single()
        check(original.name == "Generation A")
        check(preferences.load().selectedServerId == "sb-${original.profiles.first().id}")
        check(warp.load().single().name == "Original WARP")
        check(Files.readAllBytes(home.resolve("original-preferences")).contentEquals(preferences.snapshot()))
        check(Files.readAllBytes(home.resolve("original-subscriptions")).contentEquals(subscriptions.snapshot()))
        check(Files.readAllBytes(home.resolve("original-warp")).contentEquals(warp.snapshot()))
        check(Files.notExists(DesktopPaths.current.backupRollbackJournal()))
        println("OZERO_BACKUP_ABRUPT_PROCESS_RECOVERY_OK")
    }
}

/** Exact selection writer across process death; both processes use only synthetic temporary data. */
internal object DesktopSingboxInterruptedSelectionProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 2)
        val home = Path.of(args[1]).toAbsolutePath().normalize()
        check(Files.isDirectory(home))
        System.setProperty("user.home", home.toString())
        check(DesktopPaths.current.backupRollbackJournal().startsWith(home))
        val preferences = DesktopPreferencesStore()
        val store = DesktopSingboxProfileStore()
        if (args[0] == "interrupt") {
            val local = SingboxDesktopProfile.parse(cachedSource("Local").profiles.first().profileJson)
            store.save(local)
            preferences.save(
                DesktopUserPreferences(lastEngineId = "singbox", selectedServerId = local.desktopSelectionId()),
            )
            Files.write(home.resolve("original-preferences"), checkNotNull(preferences.snapshot()))
            Files.write(home.resolve("original-local"), checkNotNull(store.snapshot()))
            persistDesktopSingboxSelection(store, preferences, null) {
                check(store.load() == null && Files.exists(DesktopPaths.current.backupRollbackJournal()))
                Runtime.getRuntime().halt(73)
            }
            error("Process did not halt")
        }
        check(args[0] == "recover")
        check(store.load() == null)
        DesktopBackupRecoveryJournal().recoverIfPresent()
        val local = checkNotNull(store.load())
        check(preferences.load().selectedServerId == local.desktopSelectionId())
        check(Files.readAllBytes(home.resolve("original-preferences")).contentEquals(preferences.snapshot()))
        check(Files.readAllBytes(home.resolve("original-local")).contentEquals(store.snapshot()))
        check(Files.notExists(DesktopPaths.current.backupRollbackJournal()))
        println("OZERO_SINGBOX_SELECTION_ABRUPT_PROCESS_RECOVERY_OK")
    }
}

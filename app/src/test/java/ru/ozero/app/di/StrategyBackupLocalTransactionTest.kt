package ru.ozero.app.di

import android.content.SharedPreferences
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.app.ui.strategy.DomainList
import ru.ozero.app.ui.strategy.DomainListStore
import ru.ozero.app.ui.strategy.FileDomainListStore
import ru.ozero.app.ui.strategy.FileSavedStrategyStore
import ru.ozero.app.ui.strategy.SavedStrategyStore
import ru.ozero.app.ui.strategy.SharedPrefsStrategyTestSettingsStore
import ru.ozero.app.ui.strategy.StrategyTestSettings
import ru.ozero.app.ui.strategy.StrategyTestSettingsStore
import ru.ozero.corebackup.AppBackupData
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.corebackup.BackupCategory
import ru.ozero.corebackup.BackupDomainList
import ru.ozero.corebackup.BackupSavedStrategy
import ru.ozero.corebackup.BackupSettings
import ru.ozero.corebackup.BackupStrategy
import ru.ozero.corebackup.BackupStrategySettings
import ru.ozero.corebackup.BackupUrnetwork
import ru.ozero.corestorage.dao.AppSplitRuleDao
import ru.ozero.enginefptn.FptnConfigStore
import ru.ozero.enginescore.settings.AutoStartGateway
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.engineurnetwork.UrnetworkConfigStore
import ru.ozero.enginewarp.WarpConfigSlotStore
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class StrategyBackupLocalTransactionTest {
    @TempDir
    lateinit var root: File

    private val imported = BackupStrategy(
        settings = BackupStrategySettings(requestsPerDomain = 7),
        domainLists = listOf(BackupDomainList("fixture", "Imported list", listOf("example.invalid"), false, false)),
        savedStrategies = listOf(BackupSavedStrategy("fixture", "fixture-metadata", "Imported row", true)),
    )

    @Test
    fun `invalid local destination fails before any selected write or callback`() = runTest {
        val f = fixture()
        assertTrue(f.domainFile.mkdir())
        val previous = f.preferences.copyValues()
        var commits = 0

        assertFailsWith<IOException> { f.provider.importWithCommit(imported) { commits++ } }

        assertEquals(previous, f.preferences.copyValues())
        assertTrue(f.domainFile.isDirectory)
        assertFalse(f.savedFile.exists())
        assertEquals(0, f.preferences.commitCalls)
        assertEquals(0, commits)
    }

    @Test
    fun `failed preferences commit that mutated memory rolls back owned keys and stops before files`() = runTest {
        val f = fixture()
        val old = f.preferences.copyValues()
        f.preferences.commitResults.addAll(listOf(false, true))
        var commits = 0

        assertFailsWith<IOException> { f.provider.importWithCommit(imported) { commits++ } }

        assertEquals(old, f.preferences.copyValues())
        assertEquals(2, f.preferences.commitCalls)
        assertEquals(0, commits)
        assertFalse(f.domainFile.exists())
        assertFalse(f.savedFile.exists())
        f.provider.importWithCommit(imported) { commits++ }
        assertEquals(7, f.settings.load().requestsPerDomain)
        assertEquals(1, commits)
        assertEquals("Imported list", f.domains.load().single().name)
        assertEquals("Imported row", f.saved.load().single().name)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `callback error restores exact bytes absence and preferences then retry succeeds`(cancel: Boolean) = runTest {
        val f = fixture()
        // Readable but malformed data can still be backed up exactly before replacement.
        val originalBytes = byteArrayOf(0x5b, 0x0a, 0x7f)
        val originalFile = if (cancel) f.savedFile else f.domainFile
        val absentFile = if (cancel) f.domainFile else f.savedFile
        originalFile.writeBytes(originalBytes)
        val previous = f.preferences.copyValues()
        val failure = if (cancel) {
            CancellationException("synthetic cancellation")
        } else {
            IOException("synthetic callback failure")
        }
        var commits = 0

        val actual = assertFailsWith<Exception> {
            f.provider.importWithCommit(imported) {
                commits++
                assertEquals("Imported list", f.domains.load().single().name)
                assertEquals("Imported row", f.saved.load().single().name)
                assertEquals(7, f.settings.load().requestsPerDomain)
                throw failure
            }
        }

        assertSame(failure, actual)
        assertContentEquals(originalBytes, originalFile.readBytes())
        assertFalse(absentFile.exists())
        assertEquals(previous, f.preferences.copyValues())
        assertEquals(1, commits)
        f.provider.importWithCommit(imported) { commits++ }
        assertEquals(2, commits)
        assertEquals("Imported list", f.domains.load().single().name)
        assertEquals("Imported row", f.saved.load().single().name)
        assertEquals(7, f.settings.load().requestsPerDomain)
    }

    @Test
    fun `later file write conflict rolls back earlier write without removing unrelated data`() = runTest {
        val f = fixture()
        val previous = f.preferences.copyValues()
        val earlier = byteArrayOf(0x5b, 0x5d, 0x0a)
        f.domainFile.writeBytes(earlier)
        f.preferences.afterCommit = { call ->
            if (call == 1) assertTrue(f.savedFile.mkdir())
        }
        var commits = 0

        assertFailsWith<IOException> { f.provider.importWithCommit(imported) { commits++ } }

        assertContentEquals(earlier, f.domainFile.readBytes())
        assertTrue(f.savedFile.isDirectory)
        assertEquals(previous, f.preferences.copyValues())
        assertEquals(0, commits)
    }

    @Test
    fun `rollback conflict never overwrites a newer interactive edit and still restores other sections`() = runTest {
        val f = fixture()
        val previous = f.preferences.copyValues()
        val unrelated = DomainList("later", "Newer list", listOf("example.invalid"), false, false)

        assertFailsWith<StrategyBackupRollbackException> {
            f.provider.importWithCommit(imported) {
                f.domains.save(listOf(unrelated))
                throw IOException("synthetic callback failure")
            }
        }

        assertEquals(listOf(unrelated), f.domains.load())
        assertFalse(f.savedFile.exists())
        assertEquals(previous, f.preferences.copyValues())
    }

    @Test
    fun `rollback conflict preserves newer interactive settings and restores both files`() = runTest {
        val f = fixture()
        f.domainFile.writeText("[]\n")
        var newer: Map<String, Any>? = null

        assertFailsWith<StrategyBackupRollbackException> {
            f.provider.importWithCommit(imported) {
                f.settings.save(StrategyTestSettings(requestsPerDomain = 9))
                newer = f.preferences.copyValues()
                throw IOException("synthetic callback failure")
            }
        }

        assertEquals(newer, f.preferences.copyValues())
        assertEquals(9, f.settings.load().requestsPerDomain)
        assertEquals("[]\n", f.domainFile.readText())
        assertFalse(f.savedFile.exists())
    }

    @Test
    fun `readable malformed preferences can repair and rollback exact raw values`() = runTest {
        val f = fixture(
            mapOf(
                "byedpi_proxytest_requests_per_domain" to "wrong-type",
                "byedpi_proxytest_concurrent_limit" to setOf("old", "values"),
                "unrelated" to "keep",
            ),
        )
        val previous = f.preferences.copyValues()
        val failure = IOException("synthetic callback failure")
        var commits = 0
        val actual = assertFailsWith<IOException> {
            f.provider.importWithCommit(imported) {
                commits++
                assertEquals(7, f.settings.load().requestsPerDomain)
                assertEquals(StrategyTestSettings().concurrentLimit, f.settings.load().concurrentLimit)
                throw failure
            }
        }
        assertSame(failure, actual)
        assertEquals(1, commits)
        assertEquals(previous, f.preferences.copyValues())
        assertFalse(f.domainFile.exists())
        assertFalse(f.savedFile.exists())
        f.provider.importWithCommit(imported) { commits++ }
        assertEquals(2, commits)
        assertEquals(7, f.settings.load().requestsPerDomain)
        assertEquals(StrategyTestSettings().concurrentLimit, f.settings.load().concurrentLimit)
        assertEquals("keep", f.preferences.copyValues()["unrelated"])
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `unsupported or unreadable raw preferences refuse before any change`(unreadable: Boolean) = runTest {
        val raw = if (unreadable) 2 else setOf(3)
        val f = fixture(mapOf("byedpi_proxytest_requests_per_domain" to raw, "unrelated" to "keep"))
        val previous = f.preferences.copyValues()
        f.preferences.failSnapshot = unreadable
        var commits = 0
        assertFailsWith<IOException> { f.provider.importWithCommit(imported) { commits++ } }
        assertEquals(previous, f.preferences.copyValues())
        assertEquals(0, commits)
        assertEquals(0, f.preferences.commitCalls)
        assertFalse(f.domainFile.exists())
        assertFalse(f.savedFile.exists())
    }

    @Test
    fun `blocking local writes and rollback use IO while commit returns to caller`() = runTest {
        val caller = Thread.currentThread()
        Executors.newSingleThreadExecutor { task -> Thread(task, "fixture-local-backup-io") }
            .asCoroutineDispatcher()
            .use { io ->
                val f = fixture(ioDispatcher = io)
                val before = f.preferences.copyValues()
                val workerThreads = mutableListOf<String>()
                f.preferences.afterCommit = { workerThreads += Thread.currentThread().name }

                assertFailsWith<IOException> {
                    f.provider.importWithCommit(imported) {
                        assertSame(caller, Thread.currentThread())
                        throw IOException("synthetic callback error")
                    }
                }

                assertEquals(listOf("fixture-local-backup-io", "fixture-local-backup-io"), workerThreads)
                assertEquals(before, f.preferences.copyValues())
                assertFalse(f.domainFile.exists())
                assertFalse(f.savedFile.exists())
            }
    }

    @Test
    fun `cancel after durable local write before IO return restores attempted owner`() = runTest {
        val f = fixture(ioDispatcher = StandardTestDispatcher(testScheduler, name = "local-backup-io"))
        val before = f.preferences.copyValues()
        var commits = 0
        val job = launch(start = CoroutineStart.LAZY) {
            f.provider.importWithCommit(BackupStrategy(settings = imported.settings)) { commits++ }
        }
        f.preferences.afterCommit = { call -> if (call == 1) job.cancel() }
        job.start()
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(2, f.preferences.commitCalls)
        assertEquals(before, f.preferences.copyValues())
        assertEquals(0, commits)
        assertFalse(f.domainFile.exists())
        assertFalse(f.savedFile.exists())
    }

    @Test
    fun `default local commit stays off caller thread and callback stays on caller`() = runTest {
        val caller = Thread.currentThread()
        val preferences = PreferencesDouble(mapOf("byedpi_proxytest_requests_per_domain" to 2))
        val settings = SharedPrefsStrategyTestSettingsStore(preferences.proxy)
        // Exercise the same public three-argument JVM constructor in old and new code.
        val provider = StrategyBackupProviderImpl::class.java.getConstructor(
            StrategyTestSettingsStore::class.java,
            DomainListStore::class.java,
            SavedStrategyStore::class.java,
        ).newInstance(settings, FileDomainListStore(root), FileSavedStrategyStore(root))
        var worker: Thread? = null
        preferences.afterCommit = { worker = Thread.currentThread() }

        provider.importWithCommit(BackupStrategy(settings = imported.settings)) {
            assertSame(caller, Thread.currentThread())
        }

        assertNotSame(caller, checkNotNull(worker))
        assertEquals(7, settings.load().requestsPerDomain)
    }

    @Test
    fun `actual cancellation with newer conflicting edit reports rollback conflict across IO boundary`() = runTest {
        Executors.newSingleThreadExecutor { task -> Thread(task, "fixture-local-backup-io") }
            .asCoroutineDispatcher()
            .use { io ->
                val f = fixture(ioDispatcher = io)
                val previous = f.preferences.copyValues()
                val newer = DomainList("later", "Newer list", listOf("example.invalid"), false, false)
                var observed: Exception? = null

                val job = launch(start = CoroutineStart.LAZY) {
                    try {
                        f.provider.importWithCommit(imported) {
                            f.domains.save(listOf(newer))
                            currentCoroutineContext().cancel()
                            currentCoroutineContext().ensureActive()
                        }
                    } catch (failure: Exception) {
                        observed = failure
                    }
                }
                job.start()
                job.join()

                assertTrue(job.isCancelled)
                assertEquals(listOf(newer), f.domains.load())
                assertFalse(f.savedFile.exists())
                assertEquals(previous, f.preferences.copyValues())
                assertIs<StrategyBackupRollbackException>(observed)
            }
    }

    @Test
    fun `actual backup manager restores both real local file stores and DataStore after errors and retry`() = runTest {
        val f = fixture()
        val prefsFile = File(root, "settings.preferences_pb")
        val before = withPreferencesFile(prefsFile) { store ->
            store.edit { it[SettingsKeys.UI_LOCALE_TAG] = "ru" }
            store.data.first()
        }
        val previousBytes = prefsFile.readBytes()
        val previousSettings = f.preferences.copyValues()
        val previousListBytes = byteArrayOf(0x5b, 0x5d, 0x0a)
        f.domainFile.writeBytes(previousListBytes)
        val data = AppBackupData(
            exportedAt = "2026-05-05T00:00:00Z",
            settings = BackupSettings(
                splitMode = null, ipv6Enabled = null, autoStart = null,
                manualEngine = null, bydpiWinningArgs = null, urnetworkEnabled = null,
                urnetworkJwt = null, customDnsServers = null, hostsMode = null,
                hostsList = null, uiLocaleTag = "fr", appMode = null,
            ),
            urnetwork = BackupUrnetwork(),
            warpSlots = emptyList(),
            splitRules = emptyList(),
            strategy = imported,
        )
        val categories = setOf(BackupCategory.GENERAL_SETTINGS, BackupCategory.STRATEGY)

        assertTrue(f.savedFile.mkdir())
        withPreferencesFile(prefsFile) { store ->
            assertFailsWith<IOException> { manager(store, f.provider).import(data, categories) }
            assertEquals(before, store.data.first())
        }
        assertContentEquals(previousBytes, prefsFile.readBytes())
        assertContentEquals(previousListBytes, f.domainFile.readBytes())
        assertEquals(previousSettings, f.preferences.copyValues())
        assertTrue(f.savedFile.delete())

        withPreferencesFile(prefsFile) { store ->
            val rejecting = object : DataStore<Preferences> by store {
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                    assertEquals("Imported list", f.domains.load().single().name)
                    assertEquals("Imported row", f.saved.load().single().name)
                    assertEquals(7, f.settings.load().requestsPerDomain)
                    throw IOException("synthetic DataStore write failure")
                }
            }
            assertFailsWith<IOException> { manager(rejecting, f.provider).import(data, categories) }
        }
        assertContentEquals(previousBytes, prefsFile.readBytes())
        assertContentEquals(previousListBytes, f.domainFile.readBytes())
        assertFalse(f.savedFile.exists())
        assertEquals(previousSettings, f.preferences.copyValues())
        withPreferencesFile(prefsFile) { store ->
            assertEquals(before, store.data.first())
            manager(store, f.provider).import(data, categories)
        }
        withPreferencesFile(prefsFile) { store ->
            assertEquals("fr", store.data.first()[SettingsKeys.UI_LOCALE_TAG])
        }
        assertEquals("Imported list", f.domains.load().single().name)
        assertEquals("Imported row", f.saved.load().single().name)
        assertEquals(7, f.settings.load().requestsPerDomain)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "domain-malformed", "domain-invalid-row", "domain-trailing", "domain-nul-tail", "domain-directory",
            "saved-malformed", "saved-invalid-row", "saved-utf8", "saved-directory",
            "settings-wrong-type", "settings-unreadable",
        ],
    )
    fun `damaged selected source fails export while unrelated category succeeds`(fault: String) = runTest {
        val initial = if (fault == "settings-wrong-type") {
            mapOf("byedpi_proxytest_requests_per_domain" to "invalid fixture")
        } else {
            mapOf("byedpi_proxytest_requests_per_domain" to 2)
        }
        val f = fixture(initial)
        val domain = """[{"id":"fixture","name":"Fixture","domains":["example.invalid"]}]"""
        val saved = """[{"id":"fixture","command":"fixture-metadata"}]"""
        when (fault) {
            "domain-malformed" -> f.domainFile.writeText("[")
            "domain-invalid-row" ->
                f.domainFile.writeText(domain.replace("example.invalid", "not a domain"))
            "domain-trailing" -> f.domainFile.writeText("$domain obsolete tail")
            "domain-nul-tail" -> f.domainFile.writeText("$domain\u0000obsolete tail")
            "domain-directory" -> assertTrue(f.domainFile.mkdir())
            "saved-malformed" -> f.savedFile.writeText("[")
            "saved-invalid-row" -> f.savedFile.writeText("""[{"id":"fixture","command":"fixture","name":7}]""")
            "saved-utf8" -> {
                val corrupt = saved.replace("fixture-metadata", "\u0001").toByteArray()
                corrupt[corrupt.indexOf(1.toByte())] = 0xff.toByte()
                f.savedFile.writeBytes(corrupt)
            }
            "saved-directory" -> assertTrue(f.savedFile.mkdir())
            "settings-unreadable" -> f.preferences.failSnapshot = true
        }
        val beforeDomain = f.domainFile.takeIf(File::isFile)?.readBytes()
        val beforeSaved = f.savedFile.takeIf(File::isFile)?.readBytes()
        val beforePreferences = f.preferences.copyValues()
        val source = when {
            fault.startsWith("domain") -> "domain lists"
            fault.startsWith("saved") -> "saved strategies"
            else -> "strategy settings"
        }
        withPreferencesFile(File(root, "export.preferences_pb")) { store ->
            store.edit { it[SettingsKeys.UI_LOCALE_TAG] = "fr" }
            val backupManager = manager(store, f.provider, fptnStore = null)
            val unrelated = backupManager.export(setOf(BackupCategory.GENERAL_SETTINGS))
            assertEquals("fr", unrelated.settings.uiLocaleTag)
            assertEquals(null, unrelated.strategy)
            val failure = assertFailsWith<IOException> {
                backupManager.export(setOf(BackupCategory.GENERAL_SETTINGS, BackupCategory.STRATEGY))
            }
            assertEquals("Cannot read local $source for backup", failure.message)
        }
        assertContentEquals(beforeDomain, f.domainFile.takeIf(File::isFile)?.readBytes())
        assertContentEquals(beforeSaved, f.savedFile.takeIf(File::isFile)?.readBytes())
        assertEquals(beforePreferences, f.preferences.copyValues())
        assertEquals(0, f.preferences.commitCalls)
    }

    @Test
    fun `legitimate absence empty data and legacy metadata remain exportable`() = runTest {
        val f = fixture()
        withPreferencesFile(File(root, "export.preferences_pb")) { store ->
            val backupManager = manager(store, f.provider, fptnStore = null)
            val categories = setOf(BackupCategory.STRATEGY)
            val absent = checkNotNull(backupManager.export(categories).strategy)
            assertTrue(absent.domainLists.isEmpty())
            assertTrue(absent.savedStrategies.isEmpty())
            assertEquals(2, absent.settings?.requestsPerDomain)
            f.domainFile.writeText("[]")
            f.savedFile.writeText("[]")
            assertEquals(absent, backupManager.export(categories).strategy)
            f.domainFile.writeText("""[{"id":"d","name":"Legacy","domains":["example.invalid"]}]""")
            f.savedFile.writeText("""[{"id":"s","command":"fixture-metadata"}]""")
            val legacy = checkNotNull(backupManager.export(categories).strategy)
            assertEquals(
                listOf(BackupDomainList("d", "Legacy", listOf("example.invalid"), true, false)),
                legacy.domainLists,
            )
            assertEquals(listOf(BackupSavedStrategy("s", "fixture-metadata", null, false)), legacy.savedStrategies)
            assertEquals(0, f.preferences.commitCalls)
        }
    }

    @Test
    fun `selected export reads local sources off the calling thread and returns to it`() = runTest {
        val caller = Thread.currentThread()
        Executors.newSingleThreadExecutor { task -> Thread(task, "fixture-local-export-io") }
            .asCoroutineDispatcher().use { io ->
                val f = fixture(ioDispatcher = io)
                f.domainFile.writeText("[]")
                f.savedFile.writeText("[]")
                val workerThreads = mutableListOf<String>()
                f.preferences.beforeRead = { workerThreads += Thread.currentThread().name }
                withPreferencesFile(File(root, "export.preferences_pb")) { store ->
                    val backupManager = manager(store, f.provider, fptnStore = null)
                    assertEquals(null, backupManager.export(setOf(BackupCategory.GENERAL_SETTINGS)).strategy)
                    assertTrue(workerThreads.isEmpty())
                    val exported = backupManager.export(setOf(BackupCategory.STRATEGY))
                    assertEquals(2, exported.strategy?.settings?.requestsPerDomain)
                    assertTrue(workerThreads.isNotEmpty())
                    assertTrue(workerThreads.all { it == "fixture-local-export-io" }, workerThreads.toString())
                    assertSame(caller, Thread.currentThread())
                }
            }
    }

    private suspend fun <T> withPreferencesFile(
        file: File,
        block: suspend (DataStore<Preferences>) -> T,
    ): T {
        val job = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(job + Dispatchers.IO),
            produceFile = { file },
        )
        return try {
            block(store)
        } finally {
            job.cancelAndJoin()
        }
    }

    private fun manager(
        store: DataStore<Preferences>,
        strategy: StrategyBackupProviderImpl,
        fptnStore: FptnConfigStore? = unusedStore<FptnConfigStore>(),
    ): AppBackupManager =
        AppBackupManager(
            store,
            unusedStore<WarpConfigSlotStore>(),
            unusedStore<UrnetworkConfigStore>(),
            unusedStore<AppSplitRuleDao>(),
            fptnStore = fptnStore,
            strategyProvider = strategy,
            autoStartGateway = unusedStore<AutoStartGateway>(),
        )

    private inline fun <reified T> unusedStore(): T = Proxy.newProxyInstance(
        T::class.java.classLoader,
        arrayOf(T::class.java),
    ) { _, method, _ -> error("Unexpected unrelated store operation: ${method.name}") } as T

    @Test
    fun `no selected local sections leave files preferences unchanged and invoke callback once`() = runTest {
        val f = fixture()
        f.domainFile.writeText("[]\n")
        val previous = f.preferences.copyValues()
        var commits = 0
        f.provider.importWithCommit(BackupStrategy()) { commits++ }
        assertEquals("[]\n", f.domainFile.readText())
        assertFalse(f.savedFile.exists())
        assertEquals(previous, f.preferences.copyValues())
        assertEquals(1, commits)
        assertEquals(0, f.preferences.commitCalls)
    }

    private fun fixture(
        initial: Map<String, Any> = mapOf("byedpi_proxytest_requests_per_domain" to 2, "unrelated" to "keep"),
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Fixture {
        val preferences = PreferencesDouble(initial)
        val settings = SharedPrefsStrategyTestSettingsStore(preferences.proxy)
        val domains = FileDomainListStore(root)
        val saved = FileSavedStrategyStore(root)
        return Fixture(
            preferences,
            settings,
            domains,
            saved,
            StrategyBackupProviderImpl(settings, domains, saved, ioDispatcher),
            File(root, "domain_lists.json"),
            File(root, "saved_strategies.json"),
        )
    }

    private data class Fixture(
        val preferences: PreferencesDouble,
        val settings: SharedPrefsStrategyTestSettingsStore,
        val domains: FileDomainListStore,
        val saved: FileSavedStrategyStore,
        val provider: StrategyBackupProviderImpl,
        val domainFile: File,
        val savedFile: File,
    )

    /** Android SharedPreferences interface seam; commit(false) deliberately changes memory. */
    private class PreferencesDouble(initial: Map<String, Any>) {
        private val values = initial.toMutableMap()
        val commitResults = ArrayDeque<Boolean>()
        var commitCalls = 0
            private set
        var afterCommit: (Int) -> Unit = {}
        var failSnapshot = false
        var beforeRead: () -> Unit = {}

        val proxy = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getAll" -> {
                    beforeRead()
                    if (failSnapshot) throw IOException("synthetic unreadable snapshot")
                    copyValues()
                }
                "getInt", "getLong", "getFloat", "getBoolean", "getString" -> {
                    beforeRead()
                    values[args[0]] ?: args[1]
                }
                "edit" -> editor()
                else -> error("Unexpected SharedPreferences method: ${method.name}")
            }
        } as SharedPreferences

        fun copyValues(): Map<String, Any> = values.toMap()

        private fun editor(): SharedPreferences.Editor {
            val changes = linkedMapOf<String, Any?>()
            return Proxy.newProxyInstance(
                SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java),
            ) { editor, method, args ->
                when (method.name) {
                    "putInt", "putLong", "putFloat", "putBoolean", "putString", "putStringSet" -> {
                        changes[args[0] as String] = args[1]
                        editor
                    }
                    "remove" -> {
                        changes[args[0] as String] = null
                        editor
                    }
                    "commit", "apply" -> {
                        for ((key, value) in changes) {
                            if (value == null) values.remove(key) else values[key] = value
                        }
                        if (method.name == "commit") {
                            commitCalls++
                            afterCommit(commitCalls)
                            commitResults.removeFirstOrNull() ?: true
                        } else {
                            null
                        }
                    }
                    else -> error("Unexpected SharedPreferences.Editor method: ${method.name}")
                }
            } as SharedPreferences.Editor
        }
    }
}

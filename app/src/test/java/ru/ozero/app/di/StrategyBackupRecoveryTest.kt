package ru.ozero.app.di

import android.content.Context
import android.content.res.AssetManager
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.app.ui.strategy.DomainListStore
import ru.ozero.app.ui.strategy.PreparedStrategyBackupWrite
import ru.ozero.app.ui.strategy.SavedStrategyStore
import ru.ozero.app.ui.strategy.StrategyTestSettings
import ru.ozero.app.ui.strategy.StrategyTestSettingsStore
import ru.ozero.commonnet.NetworkProfile
import ru.ozero.corebackup.BackupCategory
import ru.ozero.corebackup.BackupDomainList
import ru.ozero.corebackup.BackupSavedStrategy
import ru.ozero.corebackup.BackupStrategy
import ru.ozero.corebackup.BackupStrategySettings
import ru.ozero.enginebyedpi.strategy.HttpSocksProbeClient
import ru.ozero.enginebyedpi.strategy.PickResult
import ru.ozero.enginescore.EngineId
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StrategyBackupRecoveryTest {
    @TempDir lateinit var root: File
    private val context = mockk<Context>()
    private val assets = mockk<AssetManager>()
    private var current = StrategyTestSettings()
    private val settings = object : StrategyTestSettingsStore {
        override fun load() = current
        override fun loadForBackup() = current
        override fun save(settings: StrategyTestSettings) {
            current = settings
        }

        override fun prepareBackupWrite(
            transform: (StrategyTestSettings) -> StrategyTestSettings,
        ): PreparedStrategyBackupWrite {
            val before = current
            val after = transform(before)
            return PreparedStrategyBackupWrite({ current = after }, { current = before })
        }
    }

    private fun provider() = BackupModule.provideStrategyBackupProvider(
        settings,
        StrategyTestModule.provideDomainListStore(context),
        StrategyTestModule.provideSavedStrategyStore(context),
    )

    private val strategy = BackupStrategy(
        settings = BackupStrategySettings(
            requestsPerDomain = 7,
            concurrentLimit = 12,
            timeoutSeconds = 4,
            delayBetweenMs = 321,
            useCustomStrategies = true,
            customStrategies = "-K\n-S",
            evolutionMode = false,
            evolutionPopulationSize = 17,
            evolutionMaxGenerations = 11,
            evolutionMutationRate = 0.3f,
            evolutionEliteCount = 5,
            evolutionTargetFitness = 0.7f,
        ),
        domainLists = listOf(
            BackupDomainList("mine", "Custom", listOf("example.org", "example.net"), false, false),
            BackupDomainList("general", "General", listOf("example.com"), true, true),
        ),
        savedStrategies = listOf(
            BackupSavedStrategy("one", "-K", "first", true),
            BackupSavedStrategy("two", "-S", null, false),
        ),
    )

    @Test
    fun fullImportReopensBothFilesAndExportsOnlyRequestedCategories() = runTest {
        every { context.filesDir } returns root
        provider().import(strategy)
        assertEquals(StrategyTestSettings(7, 12, 4, 321, true, "-K\n-S", false, 17, 11, 0.3f, 5, 0.7f), current)
        val prefs = mockk<DataStore<Preferences>> { every { data } returns flowOf(preferencesOf()) }
        val manager = BackupModule.provideAppBackupManager(
            context, prefs, mockk(), mockk(), mockk(), mockk(), provider(), mockk(), mockk(),
            autoStartGateway = mockk(), singboxProvider = mockk(),
        )
        val exported = manager.export(setOf(BackupCategory.STRATEGY))
        assertEquals(strategy, exported.strategy)
        assertTrue(exported.warpSlots.isEmpty())
        assertNull(manager.export(emptySet()).strategy)
    }

    @Test
    fun sparseSettingsMergeKeepsBothCollectionsAndNormalizesDependentEliteCount() = runTest {
        every { context.filesDir } returns root
        provider().import(strategy)
        val existing = current
        provider().import(BackupStrategy(settings = BackupStrategySettings(evolutionPopulationSize = 2)))
        assertEquals(existing.copy(evolutionPopulationSize = 2, evolutionEliteCount = 2), current)
        provider().import(BackupStrategy(settings = BackupStrategySettings()))
        provider().import(BackupStrategy())
        val result = provider().export()
        assertEquals(strategy.domainLists, result.domainLists)
        assertEquals(strategy.savedStrategies, result.savedStrategies)
        assertEquals(strategy.settings?.copy(evolutionPopulationSize = 2, evolutionEliteCount = 2), result.settings)
    }

    @Test
    fun damagedStoresRefuseExportAndUnreadableBackupSnapshotIsRefused() = runTest {
        val broken = mockk<StrategyTestSettingsStore>(relaxUnitFun = true)
        val domains = mockk<DomainListStore>()
        val saved = mockk<SavedStrategyStore>()
        every { broken.load() } throws IOException("settings")
        every { broken.loadForBackup() } throws IOException("settings")
        every { broken.prepareBackupWrite(any()) } throws IOException("settings snapshot")
        every { domains.load() } throws IOException("domains")
        every { saved.load() } throws IOException("saved")
        val backup = BackupModule.provideStrategyBackupProvider(broken, domains, saved)
        val error = assertFailsWith<IOException> { backup.export() }
        assertEquals("Cannot read local strategy settings for backup", error.message)
        verify(exactly = 0) { broken.load() }
        verify(exactly = 0) { domains.load() }
        verify(exactly = 0) { saved.load() }
        verify(exactly = 0) { domains.loadForBackup() }
        verify(exactly = 0) { saved.loadForBackup() }
        assertFailsWith<IOException> {
            backup.import(BackupStrategy(settings = BackupStrategySettings(customStrategies = "-S")))
        }
        verify(exactly = 0) { broken.save(any()) }
        verify(exactly = 0) { domains.save(any()) }
        verify(exactly = 0) { saved.save(any()) }
    }

    @Test
    fun assetFailureDoesNotDropOtherListsOrOverridePersistedActivation() {
        every { context.filesDir } returns root
        every { context.assets } returns assets
        every { assets.open(any<String>()) } throws IOException("missing")
        every { assets.open("proxytest_general.sites") } answers { " example.org \n \nexample.com".byteInputStream() }
        every { assets.open("proxytest_strategies.list") } answers { "# header\n-K\n-S\n".byteInputStream() }
        val store = StrategyTestModule.provideDomainListStore(context)
        val manager = StrategyTestModule.provideDomainListManager(context, store)
        val builtIns = manager.load()
        assertEquals(listOf("example.org", "example.com"), builtIns.single { it.id == "general" }.domains)
        assertTrue(builtIns.single { it.id == "telegram" }.domains.isEmpty())
        manager.save(manager.toggle(builtIns, "general"))
        val reopened = StrategyTestModule.provideDomainListManager(context, store).load()
        assertFalse(reopened.single { it.id == "general" }.isActive)
        val source = StrategyTestModule.provideStrategyAssetSource(context)
        assertEquals(listOf("-K", "-S"), source.loadStrategies())
        assertEquals(listOf("example.org", "example.com"), source.loadSites())
    }

    @Test
    fun automaticPickerRejectsBlankAssetsBeforeAttemptingAnyProxy() = runTest {
        every { context.assets } returns assets
        every { assets.open("byedpi_strategies.list") } answers { "# disabled".byteInputStream() }
        every { assets.open("byedpi_test_sites.list") } answers { "\n example.org\n".byteInputStream() }
        val factory = AutoStrategyPickerFactory(context, mockk())
        assertEquals(PickResult.Failed("no strategies"), factory.create().pickBest())
        every { assets.open("byedpi_strategies.list") } answers { "-K".byteInputStream() }
        every { assets.open("byedpi_test_sites.list") } answers { " \n".byteInputStream() }
        assertEquals(PickResult.Failed("no test sites"), factory.create(1100, "example.org").pickBest())
    }

    @Test
    fun historyAndResultsAreSeparatedAndOfflineNetworkHasNoSharedIdentity() {
        every { context.filesDir } returns root
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns null
        val history = StrategyTestModule.provideUsageHistoryStore(context)
        history.record("-K", "named")
        assertEquals("-K", StrategyTestModule.provideUsageHistoryStore(context).load().single().command)
        assertTrue(StrategyTestModule.provideStrategyResultsStore(context).load().isEmpty())
        assertEquals(NetworkProfile.NONE, StrategyTestModule.provideNetworkProfileDetector(context).current())
        val resources = StrategyTestModule.provideEvolutionResourcesProvider(context)
        assertEquals("unknown", resources.forNetwork("").networkId)
        assertEquals(EngineId.BYEDPI, StrategyTestModule.provideStrategyTestEnginePlugin().id)
        assertIs<HttpSocksProbeClient>(StrategyTestModule.provideStrategyProbeClientFactory().create(1090, 100))
    }
}

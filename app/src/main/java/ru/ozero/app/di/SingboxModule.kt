package ru.ozero.app.di

import android.content.Context
import android.net.ConnectivityManager
import android.os.SystemClock
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.room.Room
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.app.vpn.singboxRuntimeFingerprint
import ru.ozero.app.vpn.routing.AndroidSingboxRoutingAdapter
import ru.ozero.commonvpn.RuntimeFailureRouter
import ru.ozero.commonvpn.TunnelController
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.SingboxCandidateMemory
import ru.ozero.enginesingbox.SingboxEngine
import ru.ozero.enginesingbox.SingboxNetworkSnapshot
import ru.ozero.enginesingbox.SingboxPrefs
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EngineRuntimeConfigProvider
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.singboxroom.SingboxDatabase
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxsubscription.BundledProfileInstaller
import ru.ozero.singboxsubscription.GroupSeeder
import ru.ozero.singboxsubscription.RawUpdater
import java.io.File
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object SingboxModule {

    @Provides
    @Singleton
    fun provideSingboxCandidateMemory(@ApplicationContext context: Context): SingboxCandidateMemory {
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return SingboxCandidateMemory(SystemClock::elapsedRealtimeNanos) { SingboxNetworkSnapshot(null, 0) }
        val tracker = SingboxPhysicalNetworkTracker(connectivity)
        return SingboxCandidateMemory(SystemClock::elapsedRealtimeNanos, tracker::snapshot)
    }

    @Provides
    @Singleton
    @SingboxPrefs
    fun provideSingboxDataStore(
        @ApplicationContext context: Context,
        database: SingboxDatabase,
    ): DataStore<Preferences> =
        ProtectedSingboxPreferences(
            PreferenceDataStoreFactory.create(
                migrations = listOf(
                    ProtectedSingboxRestoreMigration(SingboxRestoreRecovery(database.restoreCommitDao())),
                    ProtectedSingboxLegacyMigration(),
                ),
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                produceFile = { context.preferencesDataStoreFile("singbox_prefs") },
            ),
        )

    @Provides
    @Singleton
    fun provideSingboxDatabase(
        @ApplicationContext context: Context,
    ): SingboxDatabase =
        Room.databaseBuilder(context, SingboxDatabase::class.java, "singbox.db")
            .addMigrations(
                SingboxDatabase.MIGRATION_1_2,
                SingboxDatabase.MIGRATION_2_3,
                SingboxDatabase.MIGRATION_3_4,
                SingboxDatabase.MIGRATION_4_5,
                SingboxDatabase.MIGRATION_5_6,
                SingboxDatabase.MIGRATION_6_7,
            )
            .addCallback(SingboxStorageUpgradeCallback())
            .build()

    @Provides
    @Singleton
    fun provideSubscriptionGroupDao(db: SingboxDatabase): SubscriptionGroupDao =
        ProtectedSubscriptionGroupDao(db.subscriptionGroupDao())

    @Provides
    @Singleton
    fun provideProxyProfileDao(db: SingboxDatabase): ProxyProfileDao =
        ProtectedProxyProfileDao(db.proxyProfileDao())

    @Provides
    @Singleton
    fun provideProxyChainDao(db: SingboxDatabase): ProxyChainDao =
        db.proxyChainDao()

    @Provides
    @Singleton
    fun provideBundledProfileInstaller(db: SingboxDatabase, profiles: ProxyProfileDao): BundledProfileInstaller =
        BundledProfileInstaller(db, profiles)

    @Provides
    @Singleton
    fun provideGroupSeeder(
        groupDao: SubscriptionGroupDao,
        @SingboxPrefs dataStore: DataStore<Preferences>,
        @ApplicationContext context: Context,
        installer: BundledProfileInstaller? = null,
    ): GroupSeeder = GroupSeeder(
        groupDao,
        SingboxPresetSeedHistory(dataStore, {
            bundledSingboxGroups(context).map {
                ru.ozero.singboxfmt.BuiltinSubscriptionIdentity.Preset(it.provider, it.id, it.url, it.previousUrls)
            }
        }) { bundledSingboxGroups(context).map { it.url } },
        installer = installer,
    ) { deletedGroupId, deletedProfileIds ->
        dataStore.edit { prefs ->
            if (prefs[SINGBOX_AUTO_GROUP_KEY] == deletedGroupId) prefs.remove(SINGBOX_AUTO_GROUP_KEY)
            prefs.remove(singboxExcludedCountriesKey(deletedGroupId))
            val selectedProfileId = prefs[SingboxProbeService.SELECTED_PROFILE_KEY]
            if (selectedProfileId != null && selectedProfileId in deletedProfileIds) {
                if (prefs[SINGBOX_PINNED_PROFILE_KEY] != selectedProfileId) {
                    prefs.remove(SingboxProbeService.SELECTED_PROFILE_KEY)
                }
                prefs.remove(SingboxProbeService.BEAN_KEY)
            }
        }
    }

    @Provides
    @Singleton
    fun provideRawUpdater(
        db: SingboxDatabase,
        groupDao: SubscriptionGroupDao,
        profileDao: ProxyProfileDao,
        @SingboxPrefs dataStore: DataStore<Preferences>,
        tunnelController: TunnelController,
    ): RawUpdater =
        RawUpdater(
            okHttpClient = SubscriptionTrustClientFactory.createSystem(),
            groupDao = groupDao,
            profileDao = profileDao,
            systemCaOkHttpClient = SubscriptionTrustClientFactory.create(),
            insecureOkHttpClient = SubscriptionTrustClientFactory.createInsecure(),
            database = db,
            directAllowed = { !tunnelController.killswitchActive.value },
            proxySession = { SubscriptionTrustClientFactory.proxySession(tunnelController) },
            reconcileCommittedSelections = { reconcileSubscriptionSelection(dataStore, profileDao) },
            pinnedProfileId = { dataStore.data.first()[SINGBOX_PINNED_PROFILE_KEY] },
            withPinnedProfile = { block ->
                withSingboxStorageCoordination {
                    dataStore.edit { prefs -> block(prefs[SINGBOX_PINNED_PROFILE_KEY]) }
                }
            },
        )

    @Provides
    @Singleton
    @IntoSet
    fun provideSingboxEngine(
        @ApplicationContext context: Context,
        @SingboxPrefs dataStore: DataStore<Preferences>,
        profileDao: ProxyProfileDao,
        proxyChainDao: ProxyChainDao,
        runtimeFailureRouter: RuntimeFailureRouter,
        routingAdapter: AndroidSingboxRoutingAdapter,
        candidateMemory: SingboxCandidateMemory,
    ): EnginePlugin = SingboxEngine(
        context = context,
        dataStore = dataStore,
        profileDao = profileDao,
        proxyChainDao = proxyChainDao,
        routingAdapter = routingAdapter,
        endpointBinary = File(context.applicationInfo.nativeLibraryDir, "libozero_endpoint.so"),
        onProcessDied = { runtimeFailureRouter.handleEngineFailure(EngineId.SINGBOX, "binder-died") },
        candidateMemory = candidateMemory,
    )

    @Provides
    @Singleton
    @IntoSet
    fun provideSingboxRuntimeConfigProvider(
        @SingboxPrefs dataStore: DataStore<Preferences>,
        profileDao: ProxyProfileDao,
        proxyChainDao: ProxyChainDao,
        settingsRepository: SettingsRepository,
    ): EngineRuntimeConfigProvider = object : EngineRuntimeConfigProvider {
        override val engineId: EngineId = EngineId.SINGBOX
        override val changes = combine(
            dataStore.data,
            profileDao.getAllFlow(),
            profileDao.getAutoCandidatesFlow(MAX_SINGBOX_RUNTIME_PROFILE_SCAN),
            proxyChainDao.getAllFlow(),
            settingsRepository.settings,
        ) { prefs, profiles, autoProfiles, chainSteps, settings ->
            singboxRuntimeFingerprint(
                prefs = prefs,
                profiles = profiles,
                chainSteps = chainSteps,
                resolveProfileById = profileDao::getById,
                autoProfiles = autoProfiles,
                ipv6Enabled = settings.ipv6Enabled,
            )
        }.filterNotNull()
        override val includeStarting: Boolean = false
        override val replayAfterStarting: Boolean = true
        override val restartReason: String = "singbox profile changed while connected -> restart"
    }

    private const val MAX_SINGBOX_RUNTIME_PROFILE_SCAN = 2_000
}

package ru.ozero.app.soak

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import ru.ozero.app.di.SingboxSubscriptionEntryPoint
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.app.workers.SubscriptionUpdateWorker
import ru.ozero.enginesingbox.SingboxEngine
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxfmt.V2RayFmt
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxfmt.VMessBean
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.RawUpdater
import java.util.concurrent.TimeUnit

internal class SoakSubscriptionFixtures {
    suspend fun loadSubscriptionProfiles(
        dependencies: SoakTestEntryPoint,
    ): Map<String, SoakProfile> {
        val groupId = dependencies.subscriptionGroupDao().insert(
            SubscriptionGroup(
                name = "Sing-box local subscription",
                subscriptionUrl = LOCAL_SUBSCRIPTION_URL,
                autoUpdate = false,
            ),
        )
        val group = requireNotNull(dependencies.subscriptionGroupDao().getById(groupId))
        check(subscriptionUpdater().refresh(group).getOrThrow() == 3) {
            "subscription must import exactly three supported profiles"
        }
        val refreshedGroup = requireNotNull(dependencies.subscriptionGroupDao().getById(groupId))
        check(refreshedGroup.lastServerCount == 3) { "subscription reported an unexpected server count" }
        val profiles = dependencies.proxyProfileDao().getByGroupId(groupId)
        check(profiles.size == 3) { "unsupported subscription profile was persisted" }
        return profiles.associate { profile ->
            val protocol = when (profile.protocolType) {
                0 -> "vless"
                1 -> "vmess"
                2 -> "trojan"
                else -> error("unexpected subscription protocol ${profile.protocolType}")
            }
            protocol to SoakProfile(protocol, profile, DEFAULT_TARGET, DEFAULT_MARKER)
        }
    }

    suspend fun seedProfile(
        dependencies: SoakTestEntryPoint,
        input: SoakProfileInput,
    ): SoakProfile {
        val groupId = dependencies.subscriptionGroupDao().insert(
            SubscriptionGroup(name = "Sing-box Reality soak", autoUpdate = false),
        )
        val bean = parseProfile(input.uri)
        val profile = ProxyProfile(
            groupId = groupId,
            name = bean.javaClass.simpleName,
            beanBlob = KryoSerializer.serialize(bean),
            protocolType = protocolType(bean),
        )
        return SoakProfile(
            protocol = input.protocol,
            profile = profile.copy(id = dependencies.proxyProfileDao().insert(profile)),
            targetUrl = input.targetUrl,
            expectedMarker = input.expectedMarker,
        )
    }

    private fun parseProfile(uri: String): AbstractBean = when {
        uri.startsWith("vless://") -> V2RayFmt.parseVLESS(uri)
        uri.startsWith("vmess://") -> V2RayFmt.parseVMess(uri)
        uri.startsWith("trojan://") -> V2RayFmt.parseTrojan(uri)
        else -> error("unsupported soak profile")
    }

    private fun protocolType(bean: AbstractBean): Int = when (bean) {
        is VLESSBean -> 0
        is VMessBean -> 1
        is TrojanBean -> 2
        else -> error("unsupported soak protocol")
    }

    suspend fun isolateSubscriptionFixtures(context: Context, dependencies: SoakTestEntryPoint) {
        val manager = WorkManager.getInstance(context)
        val tag = SubscriptionUpdateWorker::class.java.name
        // Startup seeds built-ins before enqueuing the two subscription jobs.
        withTimeout(30_000L) {
            manager.getWorkInfosByTagFlow(tag).first { it.size >= 2 }
        }
        manager.cancelAllWorkByTag(tag).result.get(10, TimeUnit.SECONDS)
        val groupDao = dependencies.subscriptionGroupDao()
        val groups = groupDao.getAll()
        check(groups.all { it.isBuiltin }) { "Soak requires a clean test installation" }
        groups.forEach { groupDao.deleteBuiltinGroupWithProfiles(it) }
        check(dependencies.proxyProfileDao().getAllFlow().first().isEmpty()) {
            "Unexpected profiles before controlled subscription import"
        }
    }

    suspend fun selectProfile(dataStore: DataStore<Preferences>, profile: ProxyProfile) {
        dataStore.edit { prefs ->
            prefs[SingboxProbeService.SELECTED_PROFILE_KEY] = profile.id
            prefs[SingboxProbeService.BEAN_KEY] = profile.beanBlob
        }
        dataStore.data.first { it[SingboxProbeService.SELECTED_PROFILE_KEY] == profile.id }
    }

    suspend fun selectAutoProfile(dataStore: DataStore<Preferences>) {
        dataStore.edit { prefs ->
            prefs[SingboxProbeService.SELECTED_PROFILE_KEY] = SingboxEngine.SELECTED_AUTO
            prefs.remove(SingboxProbeService.BEAN_KEY)
        }
        dataStore.data.first {
            it[SingboxProbeService.SELECTED_PROFILE_KEY] == SingboxEngine.SELECTED_AUTO
        }
    }

    fun subscriptionUpdater(): RawUpdater =
        EntryPointAccessors.fromApplication(
            InstrumentationRegistry.getInstrumentation().targetContext.applicationContext,
            SingboxSubscriptionEntryPoint::class.java,
        ).rawUpdater()

    private companion object {
        const val DEFAULT_TARGET = "http://10.0.2.2:18080/ozero-soak-marker"
        const val DEFAULT_MARKER = "ozero-singbox-routed"
        const val LOCAL_SUBSCRIPTION_URL = "http://10.0.2.2:18080/subscription.txt"
    }
}

internal data class SoakProfile(
    val protocol: String,
    val profile: ProxyProfile,
    val targetUrl: String,
    val expectedMarker: String,
)

internal data class SoakProfileInput(
    val protocol: String,
    val uri: String,
    val targetUrl: String,
    val expectedMarker: String,
)

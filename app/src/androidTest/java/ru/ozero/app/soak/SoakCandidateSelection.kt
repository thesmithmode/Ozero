package ru.ozero.app.soak

import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxfmt.VMessBean
import ru.ozero.singboxroom.entity.SubscriptionGroup

// Only the selected group’s dedicated VLESS inbound maps this closed port to the marker.
internal const val UNAVAILABLE_PORT = 18086
private const val GROUP_VLESS_PORT = 18087

internal suspend fun assertNoConnectionFailure(
    controller: TunnelController,
    exercise: suspend () -> Unit,
) = coroutineScope {
    val failure = launch(start = CoroutineStart.UNDISPATCHED) {
        controller.state.first { it is TunnelState.Failed }
        error("Group selection surfaced an intermediate connection failure")
    }
    try {
        exercise()
    } finally {
        failure.cancel()
    }
}

internal suspend fun withUnavailableFirstCandidate(
    dependencies: SoakTestEntryPoint,
    profiles: List<SoakProfile>,
    exercise: suspend () -> Unit,
) {
    val groups = dependencies.subscriptionGroupDao()
    val store = dependencies.singboxDataStore()
    val group = SubscriptionGroup(name = "Local selection", autoUpdate = false)
    val groupId = groups.insert(group)
    val excluded = singboxExcludedCountriesKey(groupId)
    try {
        val expected = insertCandidates(dependencies, groupId, profiles)
        store.edit {
            it[SINGBOX_AUTO_GROUP_KEY] = groupId
            it[excluded] = setOf("DE")
        }
        val plugin = dependencies.engines().single { it.id == EngineId.SINGBOX }
        val settings = dependencies.settingsRepository().settings.first()
        val config = plugin.buildManualConfigAwaitingStorage(settings) as EngineConfig.Singbox
        check(config.autoSelectProfileIds == expected) {
            "Expected only the unavailable VMess and working VLESS candidates, in that order"
        }
        val selected = KryoSerializer.deserialize<VLESSBean>(config.autoSelectBeanBlobs.last())
        check(selected.serverAddress == "10.0.2.2" && selected.serverPort == GROUP_VLESS_PORT) {
            "Selected group must use its own VLESS inbound"
        }
        exercise()
    } finally {
        store.edit {
            it.remove(SINGBOX_AUTO_GROUP_KEY)
            it.remove(excluded)
        }
        groups.delete(group.copy(id = groupId))
    }
}

private suspend fun insertCandidates(
    dependencies: SoakTestEntryPoint,
    groupId: Long,
    profiles: List<SoakProfile>,
): List<Long> {
    val dao = dependencies.proxyProfileDao()
    val local = profiles.associate { it.protocol to it.profile.copy(id = 0, groupId = groupId) }
    dao.insert(local.getValue("trojan").copy(name = "DE-01", userOrder = 0))
    val vmess = local.getValue("vmess")
    val unavailable = KryoSerializer.deserialize<VMessBean>(vmess.beanBlob).apply { serverPort = UNAVAILABLE_PORT }
    check(unavailable.serverAddress == "10.0.2.2")
    val first = dao.insert(
        vmess.copy(name = "FR-01", userOrder = 1, beanBlob = KryoSerializer.serialize(unavailable)),
    )
    val vless = local.getValue("vless")
    val dedicated = KryoSerializer.deserialize<VLESSBean>(vless.beanBlob)
    check(dedicated.serverPort != GROUP_VLESS_PORT)
    dedicated.serverPort = GROUP_VLESS_PORT
    val second = dao.insert(
        vless.copy(name = "GB-01", userOrder = 2, beanBlob = KryoSerializer.serialize(dedicated)),
    )
    return listOf(first, second)
}

package ru.ozero.enginescore.settings

import ru.ozero.enginescore.EngineId

interface EngineSettingsRepository {
    suspend fun setWarpTransport(engine: EngineId) = Unit

    suspend fun setManualEngine(engine: EngineId?)

    suspend fun setEngineAutoPriority(priority: List<EngineId>) = Unit

    suspend fun setEngineAutoPriorityIfCurrent(expected: List<EngineId>, priority: List<EngineId>): Boolean = false

    suspend fun setSingboxUseByeDpiUpstream(enabled: Boolean) = Unit

    suspend fun setOperaAutoEnabled(enabled: Boolean) = Unit

    suspend fun setOperaRegion(region: String) = Unit

    suspend fun setOperaSelection(selection: String) = Unit

    suspend fun setOperaServerAddress(address: String?) = Unit

    suspend fun setOperaServerAddressForRegion(expectedRegion: String, address: String?): Boolean = false

    suspend fun updateGfVpnOptions(transform: (GfVpnOptions) -> GfVpnOptions) = Unit

    suspend fun setUrnetworkEnabled(enabled: Boolean)

    suspend fun setUrnetworkJwt(jwt: String?)

    suspend fun setUrnetworkCountryCode(code: String?)

    suspend fun setUrnetworkCountryCodeIfCurrent(code: String, isCurrent: () -> Boolean) = Unit
}

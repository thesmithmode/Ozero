package ru.ozero.engineurnetwork

import android.util.Log
import com.bringyour.sdk.ConnectLocation
import com.bringyour.sdk.ConnectLocationId
import com.bringyour.sdk.ConnectViewController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import ru.ozero.enginescore.PersistentLoggers

internal class UrnetworkBridgeLocations(state: UrnetworkBridgeState) : UrnetworkLocationOperations {
    private val deviceRef = state.deviceRef
    private val connectVcRef = state.connectVcRef
    private val controllerGeneration = state.controllerGeneration
    private val connectionStatusSubRef = state.connectionStatusSubRef
    private val selectedLocationSubRef = state.selectedLocationSubRef
    private val connectionStatusRef = state.connectionStatusRef
    private val tunnelStartedRef = state.tunnelStartedRef
    private val connectIssuedRef = state.connectIssuedRef
    private val running = state.running
    private val preferredLocationRef = state.preferredLocationRef
    private val bridgeScope = state.bridgeScope
    private val preferredLocationConnector = state.preferredLocationConnector

    override fun connectTo(location: UrnetworkSdkBridge.LocationToken) {
        if (!running.get()) {
            PersistentLoggers.warn(TAG, "connectTo skipped - bridge not running")
            return
        }
        val sdkLoc = (location as? SdkLocationToken)?.sdk ?: return
        val cv = connectVcRef.get() ?: return
        runCatching { cv.connect(sdkLoc) }
            .onSuccess {
                persistConnectLocation(sdkLoc)
                connectIssuedRef.set(true)
            }
            .onFailure { PersistentLoggers.warn(TAG, "connect threw: ${it.message}") }
    }

    override fun connectBestAvailable() {
        if (!running.get()) {
            PersistentLoggers.warn(TAG, "connectBestAvailable skipped - bridge not running")
            return
        }
        val cv = connectVcRef.get() ?: return
        runCatching { cv.connectBestAvailable() }
            .onSuccess {
                persistLocalConnectLocation(bestAvailableConnectLocation())
                connectIssuedRef.set(true)
            }
            .onFailure { PersistentLoggers.warn(TAG, "connectBestAvailable threw: ${it.message}") }
    }

    override fun selectedLocation(): UrnetworkSdkBridge.LocationToken? {
        if (!running.get()) return null
        val loc = runCatching { connectVcRef.get()?.selectedLocation }.getOrNull() ?: return null
        return SdkLocationToken(loc)
    }

    override fun selectedLocationInfo(): UrnetworkSdkBridge.LocationInfo? {
        if (!running.get()) return null
        val loc = runCatching { connectVcRef.get()?.selectedLocation }.getOrNull() ?: return null
        val country = runCatching { loc.country }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: runCatching { loc.name }.getOrNull()?.takeIf { it.isNotBlank() }
        val code = runCatching { loc.countryCode?.trim()?.uppercase() }.getOrNull()
            ?.takeIf { it.length == 2 }
        val name = runCatching { loc.name }.getOrNull()?.takeIf { it.isNotBlank() }
        return UrnetworkSdkBridge.LocationInfo(country = country, countryCode = code, name = name)
    }

    override fun setPreferredLocation(selection: UrnetworkLocationSelection?) {
        val cleaned = selection?.normalized()
        preferredLocationRef.set(cleaned)
        Log.i(TAG, "preferredLocation set to ${cleaned?.summary() ?: "<auto>"}")
    }

    override fun connectPreferredLocation() {
        if (!running.get()) return
        val cv = connectVcRef.get() ?: return
        val device = deviceRef.get()
        val preferred = preferredLocationRef.get()
        if (preferred != null && device != null) {
            preferredLocationConnector.connect(preferred, device, cv)
            connectIssuedRef.set(true)
        }
    }

    override fun connectionStatus(): String? {
        if (!running.get()) return null
        return refreshConnectionStatus(connectVcRef.get()) ?: connectionStatusRef.get()
    }

    override fun runtimeSnapshot(): UrnetworkSdkBridge.RuntimeSnapshot {
        if (!running.get()) return UrnetworkSdkBridge.RuntimeSnapshot()
        val cv = connectVcRef.get()
        val device = deviceRef.get()
        return UrnetworkSdkBridge.RuntimeSnapshot(
            connectionStatus = refreshConnectionStatus(cv) ?: connectionStatusRef.get(),
            peers = runCatching { cv?.grid?.windowCurrentSize ?: 0 }.getOrDefault(0),
            providerStateAdded = runCatching {
                device?.windowStatus?.providerStateAdded?.toLong() ?: 0L
            }.getOrDefault(0L),
            tunnelStarted = runCatching { device?.tunnelStarted ?: tunnelStartedRef.get() }
                .getOrDefault(tunnelStartedRef.get()),
            connectIssued = connectIssuedRef.get(),
        )
    }

    private fun persistConnectLocation(location: ConnectLocation) {
        val device = deviceRef.get()
        persistLocalConnectLocation(location)
        runCatching { device?.connectLocation = location }
            .onFailure { PersistentLoggers.warn(TAG, "device connectLocation threw: ${it.message}") }
        runCatching { device?.defaultLocation = location }
            .onFailure { PersistentLoggers.warn(TAG, "device defaultLocation threw: ${it.message}") }
    }

    private fun persistObservedConnectLocation(location: ConnectLocation) {
        persistLocalConnectLocation(location)
    }

    private fun persistLocalConnectLocation(location: ConnectLocation) {
        val device = deviceRef.get()
        val localState = runCatching { device?.networkSpace?.asyncLocalState?.localState }.getOrNull()
        runCatching { localState?.connectLocation = location }
            .onFailure { PersistentLoggers.warn(TAG, "persist connectLocation threw: ${it.message}") }
        runCatching { localState?.defaultLocation = location }
            .onFailure { PersistentLoggers.warn(TAG, "persist defaultLocation threw: ${it.message}") }
    }

    override fun peerCount(): Int {
        if (!running.get()) return 0
        return runCatching { connectVcRef.get()?.grid?.windowCurrentSize ?: 0 }.getOrDefault(0)
    }

    fun attachConnectionStatusListener(cv: ConnectViewController) {
        val generation = controllerGeneration.get()
        refreshConnectionStatus(cv)
        runCatching {
            val sub = cv.addConnectionStatusListener {
                bridgeScope.launch(Dispatchers.Main.immediate) {
                    if (controllerGeneration.get() == generation) refreshConnectionStatus(cv)
                }
            }
            connectionStatusSubRef.getAndSet(sub)?.also { stale ->
                runCatching { stale.close() }
                    .onFailure { PersistentLoggers.warn(TAG, "connectionStatus stale sub.close threw: ${it.message}") }
            }
            Log.i(TAG, "connectionStatus listener attached")
        }.onFailure {
            PersistentLoggers.warn(TAG, "addConnectionStatusListener threw: ${it.message}")
        }
    }

    fun detachConnectionStatusListener() {
        connectionStatusSubRef.getAndSet(null)?.also { sub ->
            runCatching { sub.close() }
                .onFailure { PersistentLoggers.warn(TAG, "connectionStatus sub.close threw: ${it.message}") }
        }
        connectionStatusRef.set(null)
    }

    fun attachSelectedLocationListener(cv: ConnectViewController) {
        val generation = controllerGeneration.get()
        refreshSelectedLocation(cv)
        runCatching {
            val sub = cv.addSelectedLocationListener {
                bridgeScope.launch(Dispatchers.Main.immediate) {
                    if (controllerGeneration.get() == generation) refreshSelectedLocation(cv)
                }
            }
            selectedLocationSubRef.getAndSet(sub)?.also { stale ->
                runCatching { stale.close() }
                    .onFailure { PersistentLoggers.warn(TAG, "selectedLocation stale sub.close threw: ${it.message}") }
            }
            Log.i(TAG, "selectedLocation listener attached")
        }.onFailure {
            PersistentLoggers.warn(TAG, "addSelectedLocationListener threw: ${it.message}")
        }
    }

    fun detachSelectedLocationListener() {
        selectedLocationSubRef.getAndSet(null)?.also { sub ->
            runCatching { sub.close() }
                .onFailure { PersistentLoggers.warn(TAG, "selectedLocation sub.close threw: ${it.message}") }
        }
    }

    fun refreshSelectedLocation(cv: ConnectViewController?) {
        val location = runCatching { cv?.selectedLocation }.getOrNull() ?: return
        if (location.isMeaningfulConnectLocation()) {
            persistObservedConnectLocation(location)
        }
    }

    private fun refreshConnectionStatus(cv: ConnectViewController?): String? {
        val status = runCatching { cv?.connectionStatus }.getOrNull()?.takeIf { it.isNotBlank() }
        connectionStatusRef.set(status)
        Log.i(TAG, "connectionStatus=${status ?: "<null>"}")
        return status
    }

}

internal fun ConnectLocation.isMeaningfulConnectLocation(): Boolean =
    runCatching {
        connectLocationId != null ||
            countryCode?.isNotBlank() == true ||
            region?.isNotBlank() == true ||
            city?.isNotBlank() == true ||
            name?.isNotBlank() == true
    }.getOrDefault(false)

internal fun bestAvailableConnectLocation(): ConnectLocation {
    val id = ConnectLocationId()
    id.bestAvailable = true
    val location = ConnectLocation()
    location.connectLocationId = id
    location.name = "Best Available"
    return location
}

private const val TAG = "RealUrnetworkSdkBridge"

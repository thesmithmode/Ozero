package ru.ozero.engineurnetwork

import com.bringyour.sdk.ConnectViewController
import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.Sub
import com.bringyour.sdk.WalletViewController
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex

internal class UrnetworkBridgeState {
    val deviceRef = AtomicReference<DeviceLocal?>(null)
    val connectVcRef = AtomicReference<ConnectViewController?>(null)
    val controllerGeneration = AtomicLong(0L)
    val connectionStatusSubRef = AtomicReference<Sub?>(null)
    val selectedLocationSubRef = AtomicReference<Sub?>(null)
    val connectionStatusRef = AtomicReference<String?>(null)
    val tunnelStartedRef = AtomicBoolean(false)
    val connectIssuedRef = AtomicBoolean(false)
    val walletVcRef = AtomicReference<WalletViewController?>(null)
    val unpaidBytesRef = AtomicReference(0L)
    val running = AtomicBoolean(false)
    val preferredLocationRef = AtomicReference<UrnetworkLocationSelection?>(null)
    val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val preferredLocationConnector = UrnetworkPreferredLocationConnector(bridgeScope)
    val apiHelper = UrnetworkApiHelper(deviceRef, running)
    val provideControl = UrnetworkProvideControl(deviceRef, running)
    val lifecycleMutex = Mutex()
    val subscriptionBalance = UrnetworkSubscriptionBalance(deviceRef, running, controllerGeneration, lifecycleMutex)
    val locations = UrnetworkBridgeLocations(this)
    val provideOperations = UrnetworkBridgeProvide(this)
    val trafficMetrics = UrnetworkBridgeTraffic(this)
}

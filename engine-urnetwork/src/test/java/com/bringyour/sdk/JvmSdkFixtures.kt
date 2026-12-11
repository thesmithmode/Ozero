package com.bringyour.sdk

// The gomobile classes initialize native Go bindings before MockK can intercept their methods.
open class ConnectLocation {
    open var countryCode: String = ""
    open var name: String = ""
    open var region: String = ""
    open var city: String = ""
    open var country: String = ""
    open var connectLocationId: ConnectLocationId? = null
}

open class ConnectLocationId {
    open var bestAvailable: Boolean = false
}

abstract class ConnectLocationList {
    abstract fun len(): Long
    abstract fun get(index: Long): ConnectLocation?
}

abstract class FilteredLocations {
    abstract val cities: ConnectLocationList?
    abstract val regions: ConnectLocationList?
    abstract val countries: ConnectLocationList?
}

class DeviceLocal(
    private val readApi: () -> Api? = { null },
    private val openLocations: () -> LocationsViewController? = { null },
    val networkSpace: NetworkSpace = NetworkSpace(),
) : LocalState(), Sub {
    val api: Api? get() = readApi()
    var controller: ConnectViewController? = ConnectViewController()
    var contractStatus: ContractStatus? = null
    var contractListener: ContractStatusChangeListener? = null
    var refreshListener: JwtRefreshListener? = null
    var keysListener: ProvideSecretKeysListener? = null
    var loop: IoLoop? = null
    var failLoop = false
    var closeCount = 0
    var providePaused = false
    var tunnelStarted = false
    val provideEnabled = true
    val connectEnabled = true
    val offline = false
    val windowStatus = WindowStatus()
    fun openLocationsViewController(): LocationsViewController? = openLocations()
    fun openConnectViewController(): ConnectViewController? = controller
    var walletController: WalletViewController? = null
    fun openWalletViewController(): WalletViewController? = walletController
    fun addContractStatusChangeListener(listener: ContractStatusChangeListener): Sub {
        contractListener = listener
        return Sub { contractListener = null }
    }

    fun addJwtRefreshListener(listener: JwtRefreshListener): Sub {
        refreshListener = listener
        return Sub { refreshListener = null }
    }

    fun addProvideSecretKeysListener(listener: ProvideSecretKeysListener): Sub {
        keysListener = listener
        return Sub { keysListener = null }
    }

    fun initProvideSecretKeys() = keysListener!!.provideSecretKeysChanged(ProvideSecretKeyList())
    fun loadProvideSecretKeys(keys: ProvideSecretKeyList) {
        provideSecretKeys = keys
    }

    override fun close() {
        closeCount++
    }
}

class ProvideSecretKeyList
class WindowStatus(var providerStateAdded: Long = 0)
class ConnectGrid(var windowCurrentSize: Int = 0)
class ContractStatus(val insufficientBalance: Boolean, val noPermission: Boolean, val premium: Boolean)
class WindowSizeSettings {
    var windowSizeMin = 0L
    var windowSizeMax = 0L
}

class PerformanceProfile {
    var windowType = ""
    var allowDirect = false
    lateinit var windowSize: WindowSizeSettings
}

open class ConnectViewController : Sub {
    var connectionStatus: String? = null
    var selectedLocation: ConnectLocation? = null
    val grid = ConnectGrid()
    var statusListener: ConnectionStatusListener? = null
    var locationListener: SelectedLocationListener? = null
    var bestAttempts = 0
    var requested: ConnectLocation? = null
    var failConnect = false
    var failDisconnect = false
    var closed = false

    fun addConnectionStatusListener(listener: ConnectionStatusListener): Sub {
        statusListener = listener
        return Sub { statusListener = null }
    }

    fun addSelectedLocationListener(listener: SelectedLocationListener): Sub {
        locationListener = listener
        return Sub { locationListener = null }
    }

    open fun connectBestAvailable() {
        bestAttempts++
        check(!failConnect)
    }

    fun connect(location: ConnectLocation) {
        check(!failConnect)
        requested = location
    }

    fun disconnect() {
        check(!failDisconnect)
        requested = null
    }

    override fun close() {
        closed = true
    }
}

class LocationsViewController : Sub {
    lateinit var listener: FilteredLocationsListener
    var started = 0
    var stopped = 0
    var closed = 0
    var failFilter = false

    fun addFilteredLocationsListener(next: FilteredLocationsListener): Sub {
        listener = next
        return Sub {}
    }

    fun start() {
        started++
    }

    fun filterLocations(query: String) {
        check(query.isEmpty() && !failFilter)
    }

    fun stop() {
        stopped++
    }

    override fun close() {
        closed++
    }
}

fun interface FilteredLocationsListener {
    fun filteredLocationsChanged(locations: FilteredLocations?, state: String)
}

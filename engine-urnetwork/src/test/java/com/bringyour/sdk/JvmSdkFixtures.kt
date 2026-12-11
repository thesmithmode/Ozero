package com.bringyour.sdk

// The gomobile classes initialize native Go bindings before MockK can intercept their methods.
abstract class ConnectLocation {
    abstract val countryCode: String
    abstract val name: String
    abstract val region: String
    abstract val city: String
    abstract val connectLocationId: ConnectLocationId?
}

abstract class ConnectLocationId {
    abstract val bestAvailable: Boolean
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
) {
    val api: Api? get() = readApi()
    fun openLocationsViewController(): LocationsViewController? = openLocations()
}

abstract class ConnectViewController {
    abstract fun connectBestAvailable()
}

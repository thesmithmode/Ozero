package ru.ozero.desktop.engines.urnetwork

import org.json.JSONObject
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.vpn.core.withCleanupFailure

internal enum class UrnetworkServiceLoad { LOADING, READY, ERROR }

internal data class UrnetworkDesktopBalance(
    val available: Long,
    val used: Long,
    val pending: Long,
    val start: Long,
    val stale: Boolean,
)

internal data class UrnetworkDesktopServices(
    val selectedLocation: UrnetworkDesktopLocationChoice?,
    val locations: List<UrnetworkDesktopLocationItem> = emptyList(),
    val locationLoad: UrnetworkServiceLoad = UrnetworkServiceLoad.LOADING,
    val balance: UrnetworkDesktopBalance? = null,
    val balanceLoad: UrnetworkServiceLoad = UrnetworkServiceLoad.LOADING,
    val sharedTraffic: UrnetworkDesktopSharedTraffic? = null,
    val sharedTrafficLoad: UrnetworkServiceLoad = UrnetworkServiceLoad.LOADING,
)

/** One owner per authorized SDK session. All calls are serialized by the SDK session's lifetime lock. */
internal class UrnetworkDesktopServiceReader(
    private val api: UrnetworkNativeApi,
    private val device: Long,
    private val connectController: Long,
    private val clockNanos: () -> Long = System::nanoTime,
    private val closeNative: (Long, (Long) -> Unit) -> Result<Unit>,
) : AutoCloseable {
    private var locations = 0L
    private var balance = 0L
    private var latestQuery: String? = null
    private var lastLocationRequest = 0L
    private var locationLoad = UrnetworkServiceLoad.LOADING
    private var cachedLocations: List<UrnetworkDesktopLocationItem>? = null
    private var balanceStarted = false
    private val traffic = UrnetworkDesktopSharedTrafficReader(api, device, clockNanos)

    fun read(query: String): UrnetworkDesktopServices {
        val selected = runCatching { selectedLocation() }.getOrNull()
        val locationResult = runCatching { readLocations(query) }.getOrElse {
            locationLoad = UrnetworkServiceLoad.ERROR
            cachedLocations = null
            UrnetworkServiceLoad.ERROR to emptyList()
        }
        val balanceResult = runCatching { readBalance() }.getOrDefault(UrnetworkServiceLoad.ERROR to null)
        val trafficResult = traffic.read()
        return UrnetworkDesktopServices(
            selected, locationResult.second, locationResult.first,
            balanceResult.second, balanceResult.first, trafficResult.second, trafficResult.first,
        )
    }

    private fun readLocations(query: String): Pair<UrnetworkServiceLoad, List<UrnetworkDesktopLocationItem>> {
        val now = clockNanos()
        val normalized = query.trim().take(100)
        val elapsed = now - lastLocationRequest
        val needsRequest = latestQuery != normalized ||
            when (locationLoad) {
                UrnetworkServiceLoad.READY -> elapsed >= TimeUnit.MINUTES.toNanos(2)
                UrnetworkServiceLoad.ERROR -> elapsed >= TimeUnit.SECONDS.toNanos(15)
                UrnetworkServiceLoad.LOADING -> false
            }
        if (needsRequest) {
            latestQuery = normalized
            lastLocationRequest = now
            cachedLocations = null
            if (locations == 0L) {
                locations = api.urnet_device_local_open_locations_view_controller(device)
                check(locations != 0L)
            }
            // FilterLocations starts the asynchronous request itself. Calling Start here would
            // schedule an independent empty filter that could overwrite the user's search.
            api.urnet_locations_view_controller_filter_locations(locations, normalized)
            locationLoad = UrnetworkServiceLoad.LOADING
            return locationLoad to emptyList()
        }
        cachedLocations?.let { return UrnetworkServiceLoad.READY to it }
        if (locationLoad == UrnetworkServiceLoad.ERROR) return locationLoad to emptyList()
        locationLoad = when (
            UrnetworkNativeLibrary.takeString(
                api,
                api.urnet_locations_view_controller_get_filtered_location_state(locations)
            )
        ) {
            "LOCATIONS_LOADING" -> if (elapsed < LOCATION_TIMEOUT_NANOS) {
                UrnetworkServiceLoad.LOADING
            } else {
                // A provider call may never complete. Leave the visible loading
                // state and give the SDK a bounded cooldown before retrying the
                // same query (FilterLocations cancels its preceding request).
                lastLocationRequest = now
                UrnetworkServiceLoad.ERROR
            }
            "LOCATIONS_LOADED" -> {
                val raw = requireNotNull(
                    UrnetworkNativeLibrary.takeString(
                        api,
                        api.urnet_locations_view_controller_get_filtered_locations(locations)
                    )
                )
                cachedLocations = parseUrnetworkDesktopLocations(raw)
                UrnetworkServiceLoad.READY
            }
            else -> UrnetworkServiceLoad.ERROR
        }
        return locationLoad to cachedLocations.orEmpty()
    }

    private fun readBalance(): Pair<UrnetworkServiceLoad, UrnetworkDesktopBalance?> {
        if (balance == 0L) {
            balance = api.urnet_device_local_open_subscription_balance_view_controller(device)
            check(balance != 0L)
        }
        if (!balanceStarted) {
            api.urnet_subscription_balance_view_controller_start(balance)
            balanceStarted = true
        }
        // The SDK getters return zero before load; never show that as an actual balance.
        val failed = !UrnetworkNativeLibrary.takeString(
            api,
            api.urnet_subscription_balance_view_controller_get_last_fetch_error(balance)
        ).isNullOrEmpty()
        if (api.urnet_subscription_balance_view_controller_get_is_loaded(balance) == 0.toByte()) {
            return (if (failed) UrnetworkServiceLoad.ERROR else UrnetworkServiceLoad.LOADING) to null
        }
        val raw = requireNotNull(
            UrnetworkNativeLibrary.takeString(
                api,
                api.urnet_subscription_balance_view_controller_get_subscription_balance_result(balance)
            )
        )
        return UrnetworkServiceLoad.READY to parseUrnetworkDesktopBalance(raw, failed)
    }

    fun selectedLocation(): UrnetworkDesktopLocationChoice? = readUrnetworkSelectedLocation(api, connectController)

    override fun close() {
        var failure: Throwable? = null
        if (locations != 0L) {
            closeNative(locations) { api.urnet_device_local_close_locations_view_controller(device, it) }
                .onSuccess { locations = 0L }
                .onFailure { failure = failure.withCleanupFailure(it) }
        }
        if (balance != 0L) {
            closeNative(balance, api::urnet_subscription_balance_view_controller_close)
                .onSuccess { balance = 0L }
                .onFailure { failure = failure.withCleanupFailure(it) }
        }
        runCatching { traffic.close() }.onFailure { failure = failure.withCleanupFailure(it) }
        failure?.let { throw IllegalStateException("URnetwork service controllers cleanup failed", it) }
    }

    private companion object {
        val LOCATION_TIMEOUT_NANOS: Long = TimeUnit.SECONDS.toNanos(30)
    }
}

internal fun readUrnetworkSelectedLocation(api: UrnetworkNativeApi, controller: Long): UrnetworkDesktopLocationChoice? =
    UrnetworkNativeLibrary.takeString(api, api.urnet_connect_view_controller_get_selected_location(controller))
        ?.let { UrnetworkDesktopLocationChoice.fromSdk(JSONObject(it)) }

internal fun connectUrnetworkLocation(
    api: UrnetworkNativeApi,
    controller: Long,
    selected: UrnetworkDesktopLocationChoice?,
) {
    if (selected == null) {
        api.urnet_connect_view_controller_connect_best_available(controller)
    } else {
        api.urnet_connect_view_controller_connect(controller, selected.nativeJson())
    }
}

internal fun requireUrnetworkSelectedLocation(
    api: UrnetworkNativeApi,
    controller: Long,
    selected: UrnetworkDesktopLocationChoice?,
) {
    if (selected != null) {
        check(readUrnetworkSelectedLocation(api, controller)?.id == selected.id) {
            "URnetwork did not preserve the requested geographic location"
        }
    }
}

internal fun parseUrnetworkDesktopBalance(raw: String, stale: Boolean): UrnetworkDesktopBalance {
    require(raw.length <= 2 * 1024 * 1024) { "URnetwork balance result exceeds its size limit" }
    val json = JSONObject(raw)
    fun bytes(key: String): Long {
        val value = json.opt(key)
        require(value is Int || value is Long) { "URnetwork balance count is missing or invalid" }
        return (value as Number).toLong().also { require(it >= 0) }
    }
    val start = bytes("start_balance_byte_count")
    val available = bytes("balance_byte_count")
    val pending = bytes("open_transfer_byte_count")
    val used = ((start - available).coerceAtLeast(0) - pending).coerceAtLeast(0)
    return UrnetworkDesktopBalance(available, used, pending, start, stale)
}

package ru.ozero.desktop.vpn.windows

import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.vpn.routing.RouteInputs
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID

/** Encodes and validates the crash-recovery metadata stored in the persistent WFP marker. */
internal object WindowsEgressRecoveryRecordCodec {
    fun encode(record: WindowsEgressGuard.RecoveryRecord): String {
        val json = JSONObject()
            .put("version", 1)
            .put("owner", record.owner.toString())
            .put("filters", JSONArray(record.filterKeys))
        val routeArray = JSONArray()
        record.routes.forEach { route ->
            routeArray.put(
                JSONObject()
                    .put("prefix", route.destinationPrefix)
                    .put("interfaceIndex", route.interfaceIndex)
                    .put("nextHop", route.nextHop)
                    .put("metric", route.routeMetric),
            )
        }
        json.put("routes", routeArray)
        val bytes = json.toString().toByteArray(StandardCharsets.UTF_8)
        require(bytes.size <= WindowsEgressGuardLimits.MAX_RECOVERY_BYTES) {
            "WFP recovery marker is too large"
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun decode(description: String): WindowsEgressGuard.RecoveryRecord {
        val bytes = decodePayload(description)
        val json = decodeJson(bytes)
        val owner = parseOwner(json)
        val filters = parseFilterKeys(json)
        val routes = parseRoutes(json)
        return WindowsEgressGuard.RecoveryRecord(owner, filters, routes)
    }

    private fun decodePayload(description: String): ByteArray {
        val encoded = decodeDescription(description)
        val bytes = try {
            Base64.getUrlDecoder().decode(encoded)
        } catch (failure: IllegalArgumentException) {
            throw WindowsEgressGuardException("WFP recovery marker is not valid base64", failure)
        }
        if (bytes.isEmpty() || bytes.size > WindowsEgressGuardLimits.MAX_RECOVERY_BYTES) {
            throw WindowsEgressGuardException("WFP recovery marker has an invalid size")
        }
        return bytes
    }

    private fun decodeDescription(description: String): String {
        if (!description.startsWith(WindowsEgressGuard.RECOVERY_PREFIX)) {
            throw WindowsEgressGuardException("WFP recovery marker has an unknown format")
        }
        return description.substring(WindowsEgressGuard.RECOVERY_PREFIX.length)
    }

    private fun decodeJson(bytes: ByteArray): JSONObject {
        val json = try {
            JSONObject(String(bytes, StandardCharsets.UTF_8))
        } catch (failure: Throwable) {
            throw WindowsEgressGuardException("WFP recovery marker is not valid JSON", failure)
        }
        if (json.optInt("version", -1) != 1) {
            throw WindowsEgressGuardException("WFP recovery marker version is unsupported")
        }
        return json
    }

    private fun parseOwner(json: JSONObject): UUID =
        runCatching { UUID.fromString(json.getString("owner")) }.getOrElse {
            throw WindowsEgressGuardException("WFP recovery marker owner is invalid", it)
        }

    private fun parseFilterKeys(json: JSONObject): List<String> {
        val filterArray = readFilterArray(json)
        validateFilterCount(filterArray)
        return (0 until filterArray.length()).map { index ->
            runCatching { UUID.fromString(filterArray.getString(index)).toString() }.getOrElse {
                throw WindowsEgressGuardException("WFP recovery marker contains an invalid filter key", it)
            }
        }.also(::validateFilterOwnership)
    }

    private fun readFilterArray(json: JSONObject): JSONArray = json.optJSONArray("filters")
        ?: throw WindowsEgressGuardException("WFP recovery marker filter list is missing")

    private fun validateFilterCount(filterArray: JSONArray) {
        if (filterArray.length() !in 1..WindowsEgressGuardLimits.MAX_FILTERS) {
            throw WindowsEgressGuardException("WFP recovery marker filter list has an invalid size")
        }
    }

    private fun validateFilterOwnership(filters: List<String>) {
        if (WindowsEgressGuard.MARKER_FILTER_KEY !in filters || filters.size != filters.distinct().size) {
            throw WindowsEgressGuardException("WFP recovery marker filter ownership is invalid")
        }
    }

    private fun parseRoutes(json: JSONObject): List<WindowsEgressGuard.OwnedRoute> {
        val routeArray = json.optJSONArray("routes")
            ?: throw WindowsEgressGuardException("WFP recovery marker route list is missing")
        if (routeArray.length() > WindowsEgressGuardLimits.MAX_ROUTES) {
            throw WindowsEgressGuardException("WFP recovery marker route list is too large")
        }
        return (0 until routeArray.length()).map { index -> parseRoute(routeArray, index) }
    }

    private fun parseRoute(
        routeArray: JSONArray,
        index: Int,
    ): WindowsEgressGuard.OwnedRoute = try {
        val tuple = readRoute(routeArray, index)
        validateRoute(tuple)
        tuple
    } catch (failure: Exception) {
        throw WindowsEgressGuardException("WFP recovery marker contains an invalid route", failure)
    }

    private fun readRoute(routeArray: JSONArray, index: Int): WindowsEgressGuard.OwnedRoute {
        val route = routeArray.getJSONObject(index)
        return WindowsEgressGuard.OwnedRoute(
            route.getString("prefix"),
            route.getInt("interfaceIndex"),
            route.getString("nextHop"),
            route.getInt("metric"),
        )
    }

    private fun validateRoute(route: WindowsEgressGuard.OwnedRoute) {
        val network = RouteInputs.network(route.destinationPrefix)
        require(network.prefix == route.destinationPrefix)
        validateRouteNumbers(route)
        validateNextHop(route, network.address.family)
    }

    private fun validateRouteNumbers(route: WindowsEgressGuard.OwnedRoute) {
        require(route.interfaceIndex > 0 && route.routeMetric >= 0)
    }

    private fun validateNextHop(route: WindowsEgressGuard.OwnedRoute, addressFamily: Int) {
        require(RouteInputs.ip(route.nextHop).family == addressFamily)
    }
}

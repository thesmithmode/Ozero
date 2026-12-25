package ru.ozero.desktop.vpn.windows

import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.vpn.routing.RouteInputs
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID

/** Encodes and validates the crash-recovery metadata stored in the persistent WFP marker. */
internal object WindowsEgressRecoveryRecordCodec {
    private const val MAX_RECOVERY_BYTES = 1_000_000
    private const val MAX_FILTERS = 1024
    private const val MAX_ROUTES = 1024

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
        require(bytes.size <= MAX_RECOVERY_BYTES) { "WFP recovery marker is too large" }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun decode(description: String): WindowsEgressGuard.RecoveryRecord {
        if (!description.startsWith(WindowsEgressGuard.RECOVERY_PREFIX)) {
            throw WindowsEgressGuardException("WFP recovery marker has an unknown format")
        }
        val encoded = description.substring(WindowsEgressGuard.RECOVERY_PREFIX.length)
        val bytes = try {
            Base64.getUrlDecoder().decode(encoded)
        } catch (failure: IllegalArgumentException) {
            throw WindowsEgressGuardException("WFP recovery marker is not valid base64", failure)
        }
        if (bytes.isEmpty() || bytes.size > MAX_RECOVERY_BYTES) {
            throw WindowsEgressGuardException("WFP recovery marker has an invalid size")
        }
        val json = try {
            JSONObject(String(bytes, StandardCharsets.UTF_8))
        } catch (failure: Throwable) {
            throw WindowsEgressGuardException("WFP recovery marker is not valid JSON", failure)
        }
        if (json.optInt("version", -1) != 1) {
            throw WindowsEgressGuardException("WFP recovery marker version is unsupported")
        }
        val owner = runCatching { UUID.fromString(json.getString("owner")) }.getOrElse {
            throw WindowsEgressGuardException("WFP recovery marker owner is invalid", it)
        }
        val filterArray = json.optJSONArray("filters")
            ?: throw WindowsEgressGuardException("WFP recovery marker filter list is missing")
        if (filterArray.length() !in 1..MAX_FILTERS) {
            throw WindowsEgressGuardException("WFP recovery marker filter list has an invalid size")
        }
        val filters = (0 until filterArray.length()).map { index ->
            runCatching { UUID.fromString(filterArray.getString(index)).toString() }.getOrElse {
                throw WindowsEgressGuardException("WFP recovery marker contains an invalid filter key", it)
            }
        }
        if (WindowsEgressGuard.MARKER_FILTER_KEY !in filters || filters.size != filters.distinct().size) {
            throw WindowsEgressGuardException("WFP recovery marker filter ownership is invalid")
        }
        val routeArray = json.optJSONArray("routes")
            ?: throw WindowsEgressGuardException("WFP recovery marker route list is missing")
        if (routeArray.length() > MAX_ROUTES) {
            throw WindowsEgressGuardException("WFP recovery marker route list is too large")
        }
        val routes = (0 until routeArray.length()).map { index ->
            try {
                val route = routeArray.getJSONObject(index)
                val tuple = WindowsEgressGuard.OwnedRoute(
                    route.getString("prefix"),
                    route.getInt("interfaceIndex"),
                    route.getString("nextHop"),
                    route.getInt("metric"),
                )
                val network = RouteInputs.network(tuple.destinationPrefix)
                require(network.prefix == tuple.destinationPrefix)
                require(tuple.interfaceIndex > 0 && tuple.routeMetric >= 0)
                require(RouteInputs.ip(tuple.nextHop).family == network.address.family)
                tuple
            } catch (failure: Exception) {
                throw WindowsEgressGuardException("WFP recovery marker contains an invalid route", failure)
            }
        }
        return WindowsEgressGuard.RecoveryRecord(owner, filters, routes)
    }
}

package ru.ozero.desktop.engines.fptn

import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.util.concurrent.CompletableFuture

class DesktopFptnEgressTarget internal constructor(
    val interfaceName: String,
    val addresses: List<String>,
    val mtu: Int,
    val upstreamHosts: List<String>,
    val readiness: CompletableFuture<Unit>,
    val exit: CompletableFuture<Int>,
    private val processAlive: () -> Boolean,
    private val interfaceExists: () -> Boolean,
) {
    init {
        require(interfaceName == RoutePlan.FPTN_WINDOWS_INTERFACE) { "Unexpected FPTN interface" }
        require(addresses.isNotEmpty() && addresses.size <= RoutePlan.MAX_PLAN_ENTRIES) {
            "FPTN egress target requires bounded interface addresses"
        }
        addresses.forEach(RouteInputs::addressPrefix)
        require(mtu in RoutePlan.MIN_MTU..RoutePlan.MAX_MTU) { "FPTN MTU is outside the supported range" }
        require(upstreamHosts.isNotEmpty() && upstreamHosts.size <= RoutePlan.MAX_PLAN_ENTRIES) {
            "FPTN egress target requires bounded upstream endpoints"
        }
        upstreamHosts.forEach(RouteInputs::ip)
    }

    fun isReady(): Boolean = readiness.isDone && !readiness.isCompletedExceptionally &&
        !exit.isDone && runCatching(processAlive).getOrDefault(false) &&
        runCatching(interfaceExists).getOrDefault(false)

    companion object {
        internal fun create(
            plan: RoutePlan,
            processAlive: () -> Boolean,
            exit: CompletableFuture<Int>,
            interfaceExists: () -> Boolean,
        ): DesktopFptnEgressTarget {
            require(plan.interfaceName == RoutePlan.FPTN_WINDOWS_INTERFACE) { "Unexpected FPTN interface" }
            require(plan.addresses.isNotEmpty()) { "FPTN egress target has no interface addresses" }
            val upstreamHosts = plan.bypassRoutes.map { route ->
                val network = RouteInputs.network(route)
                require(network.prefix.substringAfterLast('/').toInt() == network.address.prefixBits) {
                    "FPTN upstream routes must be exact endpoint host routes"
                }
                network.address.literal
            }.distinct()
            val ready = CompletableFuture.completedFuture(Unit)
            val target = DesktopFptnEgressTarget(
                interfaceName = plan.interfaceName,
                addresses = plan.addresses.toList(),
                mtu = plan.mtu,
                upstreamHosts = upstreamHosts,
                readiness = ready,
                exit = exit,
                processAlive = processAlive,
                interfaceExists = interfaceExists,
            )
            require(target.isReady()) { "FPTN egress target is not ready" }
            return target
        }
    }
}

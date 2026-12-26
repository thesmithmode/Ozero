package ru.ozero.desktop.engines.singbox

import java.util.concurrent.atomic.AtomicInteger
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.windows.service.WindowsBrokerClassifierLease
import ru.ozero.desktop.vpn.windows.service.WindowsDirectTransport
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient

/** Owns the protected image, its registered process identity and the local Direct endpoint. */
internal class WindowsPolicyDirectSession(
    private val process: WindowsSelectablePolicyProcess,
    private val broker: WindowsNetworkBrokerClient = WindowsNetworkBrokerClient.shared,
    private val server: WindowsDirectSocksServer = WindowsDirectSocksServer(),
) {
    private var classifier: WindowsBrokerClassifierLease? = null
    private var pendingClassifier: AutoCloseable? = null
    private var pid: Long? = null
    private var endpointValue: WindowsDirectSocksEndpoint? = null
    private var transportClosed = false
    private var released = false
    private val tcpFlows = AtomicInteger()
    private val udpFlows = AtomicInteger()

    val endpoint: WindowsDirectSocksEndpoint get() = checkNotNull(endpointValue) { "Direct endpoint is unavailable" }
    val evidence: Pair<Int, Int> get() = tcpFlows.get() to udpFlows.get()

    fun prepare() {
        check(classifier == null && pendingClassifier == null && !released) { "Direct session is already prepared" }
        val owned = try {
            broker.prepareClassifier()
        } catch (failure: RouteConfigurationException) {
            pendingClassifier = failure.pendingCleanup
            throw failure
        }
        classifier = owned
        process.select(owned.executable)
        endpointValue = server.start()
    }

    fun register(processId: Long) {
        check(pid == null && processId > 0) { "Classifier identity is invalid" }
        checkNotNull(classifier).register(processId)
        pid = processId
    }

    fun activate() {
        val processId = checkNotNull(pid) { "Classifier identity was not registered" }
        val direct = broker.directBroker
        server.activate(processId) { identity, destination ->
            direct.open(identity, destination).also {
                if (destination.transport == WindowsDirectTransport.TCP) {
                    tcpFlows.incrementAndGet()
                } else {
                    udpFlows.incrementAndGet()
                }
            }
        }
    }

    fun closeTransport() {
        if (transportClosed) return
        server.close()
        transportClosed = true
    }

    fun release() {
        if (released) return
        check(transportClosed) { "Close Direct flows before releasing the classifier" }
        classifier?.close()
        classifier = null
        pendingClassifier?.close()
        pendingClassifier = null
        process.reset()
        released = true
    }
}

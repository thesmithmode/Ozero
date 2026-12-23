package ru.ozero.desktop

import java.io.IOException
import java.net.ProtocolException

/** Operations shared by the installed smoke and deterministic scenario tests. */
internal interface InstalledLinuxGfVpnPorts {
    val marker: String
    fun startPeer()
    fun stopPeer()
    fun startEngine()
    fun stopEngine()
    fun request(): String
    fun hits(): Int
    fun close()
}

internal class InstalledLinuxGfVpnScenario(
    private val ports: InstalledLinuxGfVpnPorts,
    private val reportStage: (String) -> Unit,
) {
    fun runScenarios() {
        withSmokeCleanup(ports::close) {
            stage("peer-start")
            ports.startPeer()
            repeat(2) { cycle ->
                stage("engine-start")
                ports.startEngine()
                withSmokeCleanup(
                    {
                        // Retain the traffic stage when cleanup succeeds.
                        val previous = currentStage
                        stage("engine-stop")
                        ports.stopEngine()
                        stage(previous)
                    },
                ) {
                    exerciseTraffic(cycle)
                }
            }
        }
    }

    private var currentStage = "preflight"

    private fun stage(name: String) {
        currentStage = name
        reportStage(name)
    }

    private fun exerciseTraffic(cycle: Int) {
        stage("traffic")
        stage("traffic-request")
        val response = ports.request()
        stage("traffic-marker")
        check(response == ports.marker)
        stage("traffic-hits")
        check(ports.hits() == cycle * 2 + 1)
        if (cycle != 0) return

        stage("peer-loss")
        ports.stopPeer()
        val before = ports.hits()
        val failed = try {
            ports.request()
            false
        } catch (failure: ProtocolException) {
            throw IllegalStateException("Invalid response after peer loss", failure)
        } catch (_: IOException) {
            true
        }
        check(failed) { "Traffic succeeded with the peer stopped" }
        check(ports.hits() == before) { "Traffic reached the destination without the peer" }

        stage("peer-restart")
        ports.startPeer()
        check(ports.request() == ports.marker)
        check(ports.hits() == before + 1)
    }
}

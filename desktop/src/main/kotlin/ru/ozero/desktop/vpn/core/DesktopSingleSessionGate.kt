package ru.ozero.desktop.vpn.core

internal class DesktopSingleSessionGate {
    data class Lease internal constructor(val engineId: String, val generation: Long)

    private val lock = Any()
    private var nextGeneration = 0L
    private var owner: Lease? = null

    fun acquire(engineId: String): Lease? = synchronized(lock) {
        if (owner != null) return@synchronized null
        Lease(engineId, ++nextGeneration).also { owner = it }
    }

    fun release(lease: Lease): Boolean = synchronized(lock) {
        if (owner != lease) return@synchronized false
        owner = null
        true
    }

    fun releaseIfIdle(lease: Lease?, sessionsIdle: Boolean): Boolean = synchronized(lock) {
        if (!sessionsIdle || lease == null || owner != lease) return@synchronized false
        owner = null
        true
    }

    fun owner(): Lease? = synchronized(lock) { owner }
}

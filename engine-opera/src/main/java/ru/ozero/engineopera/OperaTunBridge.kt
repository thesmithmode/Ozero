package ru.ozero.engineopera

interface OperaTunBridge {
    fun isStopConfirmed(): Boolean = true
    suspend fun start(tunFd: Int, config: String): Boolean
    suspend fun isRunning(): Boolean
    suspend fun stop()
}

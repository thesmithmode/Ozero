package ru.ozero.singboxconfig

import ru.ozero.singboxfmt.LocalProxyBean

interface LocalProxySession {
    val port: Int
    suspend fun start(bean: LocalProxyBean): Int
    fun isReady(): Boolean
    suspend fun verifyRoute(socksPort: Int): Boolean
    suspend fun stop()
}

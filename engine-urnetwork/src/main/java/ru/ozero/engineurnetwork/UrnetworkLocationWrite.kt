package ru.ozero.engineurnetwork

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val urnetworkLocationWrite = Mutex()

suspend fun <T> withUrnetworkLocationWrite(action: suspend () -> T): T =
    urnetworkLocationWrite.withLock { action() }

package ru.ozero.app.di

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val singboxStorageMutex = Mutex()

internal suspend fun <T> withSingboxStorageCoordination(block: suspend () -> T): T =
    singboxStorageMutex.withLock { block() }

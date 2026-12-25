package ru.ozero.app.ui.strategy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class DomainListFailure {
    Read,
    Write,
    InvalidDomain,
}

data class DomainListFailureReceipt(val id: Long, val kind: DomainListFailure)

/** Main-admitted local edits, serialized through both the durable receipt and its publication. */
internal class DomainListStateOwner(private val manager: DomainListManager) {
    private val operations = Mutex()
    private val _lists = MutableStateFlow<List<DomainList>>(emptyList())
    val lists = _lists.asStateFlow()
    private val _failure = MutableStateFlow<DomainListFailureReceipt?>(null)
    val failure = _failure.asStateFlow()
    private var failureId = 0L

    fun edit(
        scope: CoroutineScope,
        ioDispatcher: CoroutineDispatcher,
        transform: (List<DomainList>) -> List<DomainList>,
    ): Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        edit(ioDispatcher, transform)
    }

    suspend fun load(ioDispatcher: CoroutineDispatcher) = operations.withLock {
        try {
            _lists.value = withContext(ioDispatcher) { manager.load() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            publishFailure(DomainListFailure.Read)
        }
    }

    suspend fun edit(
        ioDispatcher: CoroutineDispatcher,
        transform: (List<DomainList>) -> List<DomainList>,
    ) = operations.withLock {
        try {
            _lists.value = withContext(ioDispatcher) { manager.update(transform) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: InvalidDomainListInputException) {
            publishFailure(DomainListFailure.InvalidDomain)
        } catch (_: Exception) {
            // A replacement may have published before receipt verification failed.
            // Re-read without seeding or replaying the edit; keep the prior verified
            // view if current data cannot be read.
            val current = try {
                withContext(ioDispatcher) { manager.readCommitted() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (current != null) _lists.value = current
            publishFailure(DomainListFailure.Write)
        }
    }

    private fun publishFailure(kind: DomainListFailure) {
        _failure.value = DomainListFailureReceipt(++failureId, kind)
    }

    fun dismissFailure(id: Long) {
        _failure.update { current -> if (current?.id == id) null else current }
    }
}

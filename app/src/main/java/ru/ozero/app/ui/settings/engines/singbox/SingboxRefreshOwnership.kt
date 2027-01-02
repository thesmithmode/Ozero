package ru.ozero.app.ui.settings.engines.singbox

/** Tracks active refreshes and UI publication order on the ViewModel dispatcher independently per group. */
internal class SingboxRefreshOwnership(private val onIdle: (Long) -> Unit) {
    private class GroupOwners {
        val active = mutableMapOf<Any, Long?>()
        var nextOrder = 0L
        var lastPublished = -1L
    }

    private val ownersByGroup = mutableMapOf<Long, GroupOwners>()

    fun begin(groupId: Long): Any = Any().also {
        val group = ownersByGroup.getOrPut(groupId) { GroupOwners() }
        group.active[it] = null
    }

    fun owns(groupId: Long, owner: Any): Boolean = ownersByGroup[groupId]?.active?.containsKey(owner) == true

    fun resultReady(groupId: Long, owner: Any) {
        val group = ownersByGroup[groupId] ?: return
        if (owner in group.active && group.active[owner] == null) {
            // Requests can wait behind the same storage refresh; order observed results, not clicks.
            group.active[owner] = group.nextOrder++
        }
    }

    fun claimPublication(groupId: Long, owner: Any): Boolean {
        val group = ownersByGroup[groupId] ?: return false
        val order = group.active[owner] ?: return false
        if (order < group.lastPublished) return false
        // A completed newer publication stays authoritative until all older owners have settled.
        group.lastPublished = order
        return true
    }

    fun finish(groupId: Long, owner: Any) {
        val group = ownersByGroup[groupId] ?: return
        if (owner !in group.active) return
        group.active.remove(owner)
        if (group.active.isEmpty()) {
            ownersByGroup.remove(groupId)
            onIdle(groupId)
        }
    }

    fun forget(groupId: Long) {
        if (ownersByGroup.remove(groupId) != null) onIdle(groupId)
    }

    fun cancelAll() = ownersByGroup.clear()
}

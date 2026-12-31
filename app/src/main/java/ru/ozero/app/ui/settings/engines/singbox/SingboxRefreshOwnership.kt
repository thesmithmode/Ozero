package ru.ozero.app.ui.settings.engines.singbox

/** Tracks concurrent refreshes on the ViewModel dispatcher independently for each group. */
internal class SingboxRefreshOwnership(private val onIdle: (Long) -> Unit) {
    private val ownersByGroup = mutableMapOf<Long, MutableSet<Any>>()

    fun begin(groupId: Long): Any = Any().also {
        ownersByGroup.getOrPut(groupId) { mutableSetOf() }.add(it)
    }

    fun owns(groupId: Long, owner: Any): Boolean = owner in ownersByGroup[groupId].orEmpty()

    fun finish(groupId: Long, owner: Any) {
        val owners = ownersByGroup[groupId] ?: return
        if (owners.remove(owner) && owners.isEmpty()) {
            ownersByGroup.remove(groupId)
            onIdle(groupId)
        }
    }

    fun cancelAll() = ownersByGroup.clear()
}

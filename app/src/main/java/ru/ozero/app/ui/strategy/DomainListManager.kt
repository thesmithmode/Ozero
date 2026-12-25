package ru.ozero.app.ui.strategy

import java.util.UUID

class DomainListManager(
    private val store: DomainListStore,
    private val builtInLists: List<DomainList>,
) {

    fun load(): List<DomainList> {
        val loaded = store.loadOrSeed(builtInLists)
        return if (loaded.defaultsSeeded) loaded.lists else syncBuiltIns(loaded.lists)
    }

    private fun syncBuiltIns(stored: List<DomainList>): List<DomainList> {
        val storedById = stored.associateBy { it.id }
        val result = mutableListOf<DomainList>()
        for (builtIn in builtInLists) {
            val existing = storedById[builtIn.id]
            if (existing != null) {
                result += existing.copy(domains = builtIn.domains, isBuiltIn = true)
            } else {
                result += builtIn
            }
        }
        stored.filter { !it.isBuiltIn }.forEach { result += it }
        return result
    }

    fun getActiveDomains(lists: List<DomainList>): List<String> = DomainListPolicy.activeDomains(lists)

    fun toggle(lists: List<DomainList>, id: String): List<DomainList> =
        lists.map { if (it.id == id) it.copy(isActive = !it.isActive) else it }

    fun addCustom(lists: List<DomainList>, name: String, domains: List<String>): List<DomainList> =
        lists + DomainList(id = UUID.randomUUID().toString(), name = name, domains = domains)

    fun delete(lists: List<DomainList>, id: String): List<DomainList> =
        lists.filter { it.id != id }

    fun resetToDefaults(lists: List<DomainList>): List<DomainList> =
        builtInLists + lists.filter { !it.isBuiltIn }

    fun save(lists: List<DomainList>) = store.save(lists)

    /** Apply a logical edit to current owned data and return the committed managed view. */
    fun update(transform: (List<DomainList>) -> List<DomainList>): List<DomainList> =
        syncBuiltIns(store.update { current -> transform(syncBuiltIns(current)) })

    /** Read the latest managed view without seeding or performing another edit. */
    fun readCommitted(): List<DomainList>? = store.readCommitted()?.let(::syncBuiltIns)

    companion object {
        val BUILT_IN_CONFIGS = DomainListPolicy.BUILT_IN_CONFIGS
    }
}

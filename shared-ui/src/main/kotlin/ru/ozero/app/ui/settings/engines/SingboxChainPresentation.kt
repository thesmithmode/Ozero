package ru.ozero.app.ui.settings.engines

data class SingboxChainItem<T, ID>(val id: ID, val profile: T?)
data class SingboxChainPresentation<T, ID>(
    val chain: List<SingboxChainItem<T, ID>>,
    val addable: List<T>,
    val canReorder: Boolean,
)

fun <T, ID> singboxChainPresentation(
    profiles: List<T>,
    profileId: (T) -> ID,
    selectedProfileId: ID?,
    chainProfileIds: List<ID>,
    blockingMissingIds: Set<ID> = emptySet(),
): SingboxChainPresentation<T, ID> {
    val byId = profiles.associateBy(profileId)
    return SingboxChainPresentation(
        chain = chainProfileIds.mapNotNull { id ->
            val profile = byId[id]
            when {
                profile != null && id != selectedProfileId -> SingboxChainItem(id, profile)
                profile == null && id in blockingMissingIds -> SingboxChainItem<T, ID>(id, null)
                else -> null
            }
        },
        addable = profiles.filter { profileId(it) != selectedProfileId && profileId(it) !in chainProfileIds },
        canReorder = chainProfileIds.all { it in byId && it != selectedProfileId },
    )
}

fun <T, ID> singboxMoveChain(
    actual: List<ID>, snapshot: List<ID>, profiles: List<T>, profileId: (T) -> ID,
    selectedProfileId: ID?, id: ID, delta: Int,
): List<ID>? {
    if (delta !in listOf(-1, 1) ||
        actual != snapshot ||
        !singboxChainPresentation(profiles, profileId, selectedProfileId, actual).canReorder
    ) {
        return null
    }
    val from = actual.indexOf(id)
    if (from < 0 || from + delta !in actual.indices) return null
    return actual.toMutableList().apply { add(from + delta, removeAt(from)) }
}

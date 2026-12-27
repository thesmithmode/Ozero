package ru.ozero.app.ui.components

import ru.ozero.enginescore.EngineId

/** WARP and MASQUE keep distinct engine identities while sharing one visible choice. */
fun visibleTransportEngine(engine: EngineId?): EngineId? =
    visibleTransportEngineId(engine?.name)?.let { id -> EngineId.entries.firstOrNull { it.name == id } }

fun visibleTransportEngineId(engineId: String?): String? =
    if (engineId == EngineId.MASQUE.name) EngineId.WARP.name else engineId

fun visibleTransportOrder(priority: List<EngineId>): List<EngineId> =
    priority.mapNotNull(::visibleTransportEngine).distinct()

fun selectedTransportEngine(choice: EngineId?, current: EngineId?): EngineId? =
    if (choice == EngineId.WARP && current == EngineId.MASQUE) current else choice

/** Auto stores one priority per engine, including separate WARP and MASQUE entries. */
fun <T> moveTransportPriority(priority: List<T>, choice: T, delta: Int): List<T> {
    if (delta != -1 && delta != 1) return priority
    val index = priority.indexOf(choice)
    val target = index + delta
    if (index < 0 || target !in priority.indices) return priority
    return priority.toMutableList().apply {
        removeAt(index)
        add(target, choice)
    }
}

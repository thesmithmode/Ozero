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

/** Move the whole visible WARP transport group while retaining both engine ids. */
fun moveTransportPriority(priority: List<EngineId>, choice: EngineId, delta: Int): List<EngineId> {
    val moved = moveVisibleTransportPriorityIds(
        priority = priority.map { it.name },
        choice = choice.name,
        delta = delta,
        visible = { id -> EngineId.entries.firstOrNull { it.name == id }?.isStub == false },
    )
    val byName = EngineId.entries.associateBy { it.name }
    return moved.mapNotNull(byName::get)
}

fun moveVisibleTransportPriorityIds(
    priority: List<String>,
    choice: String,
    delta: Int,
    visible: (String) -> Boolean = { true },
): List<String> {
    if (delta != -1 && delta != 1) return priority
    val selected = visibleTransportEngineId(choice) ?: return priority
    val order = priority.filter(visible).mapNotNull(::visibleTransportEngineId).distinct()
    val index = order.indexOf(selected)
    if (index < 0) return priority
    val neighbor = order.getOrNull(index + delta) ?: return priority
    val moving = priority.filter { visibleTransportEngineId(it) == selected }
    val rest = priority.filterNot { visibleTransportEngineId(it) == selected }
    val neighborIndexes = rest.indices.filter { visibleTransportEngineId(rest[it]) == neighbor }
    if (neighborIndexes.isEmpty()) return priority
    val insertion = if (delta < 0) neighborIndexes.first() else neighborIndexes.first() + 1
    return rest.toMutableList().apply { addAll(insertion, moving) }
}

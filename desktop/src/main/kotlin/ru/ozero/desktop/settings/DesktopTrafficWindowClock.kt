package ru.ozero.desktop.settings

internal class DesktopTrafficWindowClock(
    val nowMs: () -> Long,
    val waitMs: suspend (Long) -> Unit,
)

// The wall clock can move independently of coroutine delays. Check at least once a minute
// between exact boundaries, and avoid rebuilding unchanged history windows.
private const val MAX_WALL_RECHECK_MS = 60_000L

internal suspend fun watchTrafficWindowTime(
    initialNow: Long,
    clock: DesktopTrafficWindowClock,
    nextBoundary: (Long) -> Long?,
    publish: (Long) -> Unit,
) {
    var now = initialNow
    var next = nextBoundary(now) ?: return
    while (true) {
        clock.waitMs((next - clock.nowMs()).coerceIn(1L, MAX_WALL_RECHECK_MS))
        val updated = clock.nowMs()
        if (updated < now || updated >= next) {
            now = updated
            publish(now)
            next = nextBoundary(now) ?: return
        }
    }
}

package ru.ozero.desktop.engines.singbox

/** Per-session progress for a single controlled exchange. Never retain log bodies or addresses. */
internal class SingboxRouteTrace {
    enum class Stage { EMPTY, INBOUND, OUTBOUND, CLOSED, FINISHED, ERROR }

    @Volatile
    var stage = Stage.EMPTY
        private set
    private var stream: String? = null

    fun inbound(id: String) {
        stream = id
        stage = Stage.INBOUND
    }

    fun advance(id: String, next: Stage) {
        if (stream == id) stage = next
    }
}

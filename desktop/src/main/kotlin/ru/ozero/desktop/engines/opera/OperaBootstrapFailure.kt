package ru.ozero.desktop.engines.opera

/** Only fixed, non-sensitive classifications leave the child-process output boundary. */
internal object OperaBootstrapFailure {
    enum class Stage { REGISTER, DEVICE_REGISTER, DISCOVER }
    enum class Category { TIMEOUT, DNS, TLS, HTTP, API, CONNECTION, EMPTY }
    data class Observation(val stage: Stage, val category: Category?, val terminal: Boolean)

    private val line = Regex(
        """MAIN {4}: \d{4}/\d{2}/\d{2} \d{2}:\d{2}:\d{2} main\.go:\d+: (WARNING  |CRITICAL )(.*)""",
    )
    private val stages = listOf(
        "anonymous registration" to Stage.REGISTER,
        "device registration" to Stage.DEVICE_REGISTER,
        "discover" to Stage.DISCOVER,
    )
    private val apiError = Regex("""^API responded with error message: code=-?\d+, msg=\".*""")
    private val httpError = Regex("""^bad http status: \d{3}(?: .*)?, headers: .*""")

    fun parse(raw: String): Observation? {
        val match = line.matchEntire(raw) ?: return null
        val terminal = match.groupValues[1] == "CRITICAL "
        val body = match.groupValues[2]
        val stageAndError = stages.firstNotNullOfOrNull { (name, stage) ->
            val prefix = if (terminal) {
                "All attempts for action \"$name\" have failed. Last error: "
            } else {
                "Action \"$name\" failed: "
            }
            body.takeIf { it.startsWith(prefix) }?.let { stage to it.removePrefix(prefix) }
        } ?: return null
        return Observation(stageAndError.first, classify(stageAndError.first, stageAndError.second), terminal)
    }

    private fun classify(stage: Stage, error: String): Category? {
        if (apiError.matches(error)) return Category.API
        if (httpError.matches(error)) return Category.HTTP
        if (stage == Stage.DISCOVER && error == "empty endpoints list!") return Category.EMPTY
        val detail = if (error.startsWith("Post \"") || error.startsWith("Get \"")) {
            error.substringAfter("\": ", "")
        } else {
            error
        }
        return when {
            isTimeout(detail) -> Category.TIMEOUT
            detail.startsWith("dial tcp:") && detail.endsWith("no such host") -> Category.DNS
            isTlsFailure(detail) -> Category.TLS
            isConnectionRefused(detail) -> Category.CONNECTION
            else -> null
        }
    }

    private fun isTimeout(detail: String): Boolean =
        detail == "context deadline exceeded" ||
            detail.endsWith("i/o timeout") ||
            detail.endsWith("(Client.Timeout exceeded while awaiting headers)")

    private fun isTlsFailure(detail: String): Boolean =
        detail.startsWith("tls:") ||
            detail.startsWith("x509:") ||
            detail.startsWith("remote error: tls:")

    private fun isConnectionRefused(detail: String): Boolean {
        if (!detail.startsWith("dial tcp ")) return false
        return detail.endsWith("connection refused") ||
            detail.endsWith("No connection could be made because the target machine actively refused it.")
    }
}

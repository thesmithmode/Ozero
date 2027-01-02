package ru.ozero.app.ui

import java.io.File
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TrafficStatsCardSentinelTest {
    private val source by lazy {
        File(System.getProperty("user.dir") ?: ".", "src/main/java/ru/ozero/app/ui/MainScreen.kt").readText()
    }
    private fun shared(name: String) = File(
        System.getProperty("user.dir") ?: ".",
        "../shared-ui/src/main/kotlin/ru/ozero/app/ui/components/$name.kt",
    ).readText()

    @Test
    fun `missing Android stats produce visible zero values`() {
        val model = source.substringAfter("private fun homeTrafficModel(")
            .substringBefore("internal fun pickStatusLabelRes(")
        assertTrue(model.contains("stats: TunnelStats?"))
        assertTrue(model.contains("stats?.bpsIn ?: 0.0"))
        assertTrue(model.contains("stats?.bpsOut ?: 0.0"))
        assertTrue(model.contains("stats?.rxBytes ?: 0L"))
        assertTrue(model.contains("stats?.txBytes ?: 0L"))
        assertTrue(model.contains("totalsAvailable = true, speedAvailable = true"))
        assertTrue(model.contains("stats?.sessionStartElapsedMs?.let"))
        assertTrue(model.contains("HomeSessionElapsedClock(it, SystemClock::elapsedRealtime)"))
    }

    @Test
    fun `shared timer stops for inactive sessions`() {
        val state = shared("HomeTrafficState")
        val card = shared("HomeTrafficCard")
        assertTrue(card.contains("rememberHomeTrafficState(model.sessionStartMs, model.elapsedClock)"))
        assertTrue(card.contains("val elapsedClock: HomeSessionElapsedClock? = null"))
        assertTrue(state.contains("LaunchedEffect(sessionStartMs, elapsedClock?.startMs)"))
        assertTrue(state.contains("if (sessionStartMs <= 0L && elapsedClock == null) return@LaunchedEffect"))
    }

    @Test
    fun `traffic is supplied independently of connected state and rendered by shared cards`() {
        val badges = source.substringAfter("private fun expertStatusModel(")
            .substringBefore("internal fun resolveUiSelectedEngine(")
        assertTrue(badges.contains("traffic = homeTrafficModel(stats, speedHistory"))
        assertTrue(badges.contains("ip = if (visualConnected)"))
        assertFalse(Regex("if\\s*\\(\\s*stats\\s*!=\\s*null\\s*\\)").containsMatchIn(badges))
        val cards = shared("HomeStatus")
        assertTrue(
            cards.contains(
                "if (traffic != null) HomeTrafficCard(traffic, compact, Modifier.padding(horizontal = 16.dp))",
            ),
        )
        assertTrue(shared("HomeTrafficCard").contains("TrafficCard("))
        assertFalse(source.contains("TrafficCard("))
    }
}

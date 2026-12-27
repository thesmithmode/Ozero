package ru.ozero.app.ui.logs

import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import ru.ozero.enginescore.RouteLogEvent
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RouteOutbound
import ru.ozero.enginescore.RoutePath

internal val logComparisonInput = "vless://secret@example.invalid " +
    List(16) { "diagnostic message" }.joinToString(" ")

internal val comparisonRouteEvents = listOf(
    RouteLogEvent(1L, RouteNetwork.TCP, RoutePath.DIRECT, 2_000L),
    RouteLogEvent(2L, RouteNetwork.UDP, RoutePath.PROXY, 3_000L, RouteOutbound.HYSTERIA2),
)

internal fun SemanticsNodeInteractionsProvider.checkRouteFilter() {
    val route = onNodeWithTag("logs_filter_route")
    route.assertIsDisplayed().assertIsNotSelected().performClick()
    route.assertIsSelected()
    onNodeWithText("comparison info").assertDoesNotExist()
    val first = onNodeWithText("#1 TCP DIRECT").assertIsDisplayed()
    val second = onNodeWithText("#2 UDP PROXY HYSTERIA2").assertIsDisplayed()
    check(first.fetchSemanticsNode().boundsInRoot.bottom <= second.fetchSemanticsNode().boundsInRoot.top)
}

internal fun SemanticsNodeInteractionsProvider.checkRouteFilterReset() {
    onNodeWithTag("logs_filter_route").assertDoesNotExist()
    onNodeWithText("#2 UDP PROXY HYSTERIA2").assertDoesNotExist()
    onNodeWithText("comparison info").assertIsDisplayed()
}

package ru.ozero.desktop.settings

import java.net.URI
import java.util.Base64
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.DesktopHomeAccess
import ru.ozero.desktop.LocalDesktopHomeAccess
import ru.ozero.desktop.LocalDesktopSessionStatus
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.enginewarp.WarpEditDraft

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.warpProfileAction(name: String, edit: Boolean): SemanticsNodeInteraction {
    val buttons = onAllNodes(
        hasClickAction() and hasAnyAncestor(isSelectable() and hasAnyDescendant(hasText(name))),
        useUnmergedTree = true,
    )
    buttons.assertCountEquals(2)
    return buttons[if (edit) 0 else 1]
}

@OptIn(ExperimentalTestApi::class)
internal abstract class WarpProfileSettingsScreenTestFixture {
    protected val stopped = DesktopWarpConnection.Snapshot(
        state = DesktopWarpConnection.State.STOPPED,
        operationPending = false,
        errorMessage = null,
        activeProfileName = null,
        peerHandshakeConfirmed = false,
        receivedBytes = null,
        sentBytes = null,
    )

    protected class Calls {
        val events = mutableListOf<String>()
        val edits = mutableListOf<WarpEditDraft>()
        val openedInfoLinks = mutableListOf<URI>()
        var acceptEdit = false
    }

    protected data class State(
        val profiles: List<DesktopWarpProfileSlot>,
        val selected: String?,
        val snapshot: DesktopWarpConnection.Snapshot,
        val importError: String? = null,
        val importSuccessCount: Int = 0,
        val registering: Boolean = false,
        val progress: String? = null,
        val current: Int = 0,
        val total: Int = 0,
        val cooldownMs: Long = 0L,
        val sessionStatus: String? = null,
        val access: DesktopHomeAccess = DesktopHomeAccess.Standard,
        val sharedPolicy: Boolean = false,
    )

    protected fun ComposeUiTest.render(
        initial: State,
        calls: Calls,
        canOpenInfoLinks: Boolean = true,
        languageTag: String = "ru",
        openInfoLink: ((URI) -> Unit)? = null,
    ): (State) -> Unit {
        var state by mutableStateOf(initial)
        setContent {
            Box(Modifier.size(900.dp, 1400.dp)) {
                CompositionLocalProvider(
                    LocalDesktopSessionStatus provides state.sessionStatus,
                    LocalDesktopHomeAccess provides state.access,
                    LocalWarpInfoLinkEnvironment provides WarpInfoLinkEnvironment(
                        openLink = openInfoLink ?: { uri ->
                            if (!canOpenInfoLinks) error("browser unavailable")
                            calls.openedInfoLinks.add(uri)
                            Unit
                        },
                    ),
                ) {
                    OzeroDesktopTheme(languageTag = languageTag) {
                        WarpProfileSettingsScreen(
                            profiles = state.profiles,
                            selectedProfileId = state.selected,
                            importError = state.importError,
                            importSuccessCount = state.importSuccessCount,
                            connectionSnapshot = state.snapshot,
                            registrationInProgress = state.registering,
                            registrationProgress = state.progress,
                            registrationCurrent = state.current,
                            registrationTotal = state.total,
                            cooldownRemainingMs = state.cooldownMs,
                            actions = WarpProfileActions(
                                sharedPolicy = state.sharedPolicy,
                                onGenerate = { calls.events += "generate" },
                                onCancelGenerate = { calls.events += "cancel" },
                                onImport = { calls.events += "import" },
                                onSelect = { calls.events += "select:$it" },
                                onEdit = { draft ->
                                    calls.edits += draft
                                    calls.acceptEdit
                                },
                                onDelete = { calls.events += "delete:$it" },
                            ),
                        )
                    }
                }
            }
        }
        return { next ->
            state = next
            waitForIdle()
        }
    }

    protected fun ComposeUiTest.click(
        text: String,
        index: Int = 0,
        substring: Boolean = false,
    ): SemanticsNodeInteraction =
        onAllNodesWithText(text, substring = substring)[index].also {
            it.performScrollTo()
            it.performClick()
            waitForIdle()
        }

    protected fun slot(
        id: String,
        name: String,
        ipv6: Boolean,
        endpoint: String = "198.51.100.1:2408",
        ipv6Address: String = "2606:4700:110:8a36::2",
    ): DesktopWarpProfileSlot = DesktopWarpProfileSlot(
        id = id,
        name = name,
        profile = when (
            val parsed = DesktopWarpProfile.parse(
                """
                [Interface]
                PrivateKey = ${Base64.getEncoder().encodeToString(ByteArray(32) { 1 })}
                Address = 10.64.0.2/32${if (ipv6) ", $ipv6Address/128" else ""}
                DNS = 1.1.1.1
                MTU = 1280
                Jc = 5
                Jmin = 100
                Jmax = 200

                [Peer]
                PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                AllowedIPs = 0.0.0.0/0
                Endpoint = $endpoint
                PersistentKeepalive = 25
                """.trimIndent(),
            )
        ) {
            is DesktopWarpProfileResult.Parsed -> parsed.profile
            else -> error("Test profile must parse")
        },
    )
}

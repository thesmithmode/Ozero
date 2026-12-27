package ru.ozero.app.ui.settings.engines

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import ru.ozero.app.ui.settings.engines.singbox.ByeDpiChainState
import ru.ozero.app.ui.settings.engines.singbox.ByeDpiChainViewModel

internal fun singboxChainTestViewModel(): ByeDpiChainViewModel =
    mockk<ByeDpiChainViewModel>(relaxed = true).also {
        every { it.state } returns MutableStateFlow(ByeDpiChainState(available = true, idle = true))
    }

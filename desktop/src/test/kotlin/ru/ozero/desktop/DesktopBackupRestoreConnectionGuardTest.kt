package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

internal class DesktopBackupRestoreConnectionGuardTest : MainDesktopActionFixture() {
    @ParameterizedTest
    @EnumSource(DesktopEngineOption::class)
    fun `restore rejects each engine before starting any owner`(engine: DesktopEngineOption) {
        desktop.desktopBackupRestoring = true

        assertEquals(
            DesktopEngineStartOutcome.Rejected,
            desktop.startDesktopEngineAttempt(engine.name, false).getNow(null),
        )
        desktop.connectDesktopEngine()
        assertFalse(desktop.autoConnectPending)
    }
}

package ru.ozero.desktop.vpn.windows.service

import ru.ozero.desktop.vpn.routing.WindowsDnsOwner
import ru.ozero.desktop.vpn.routing.WindowsDnsRecord
import ru.ozero.desktop.vpn.routing.WindowsDnsSnapshot

internal fun WindowsNetworkServiceJournal.recordTestDns(index: Int, previous: WindowsDnsSnapshot) {
    require(index > 0)
    recordOwned(
        WindowsDnsRecord(
            WindowsDnsOwner(index, "00000000-0000-0000-0000-000000000001", "ozeroTest"),
            previous,
            WindowsDnsSnapshot(emptyList(), emptyList()),
        ),
    )
}

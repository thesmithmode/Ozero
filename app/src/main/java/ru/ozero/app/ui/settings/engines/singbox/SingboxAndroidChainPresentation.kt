package ru.ozero.app.ui.settings.engines.singbox

import ru.ozero.app.ui.settings.engines.SingboxChainPresentation
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxroom.entity.ProxyProfile

internal fun ProxyProfile.isChainEligible(): Boolean =
    protocolType != PersistedProtocol.LOCAL_PROXY.id && protocolType != PersistedProtocol.ENTERPRISE_VPN.id

internal fun SingboxChainPresentation<ProxyProfile, Long>.withEligibleAndroidAdditions():
    SingboxChainPresentation<ProxyProfile, Long> = copy(addable = addable.filter(ProxyProfile::isChainEligible))

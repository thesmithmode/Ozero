package ru.ozero.singboxfmt

fun AbstractBean.protocolLabel(): String = when (this) {
    is VLESSBean -> "VLESS"
    is VMessBean -> "VMESS"
    is TrojanBean -> "TROJAN"
    is ShadowsocksBean -> "SHADOWSOCKS"
    is Hysteria2Bean -> "HYSTERIA2"
    is TuicBean -> "TUIC"
    is AnyTlsBean -> "ANYTLS"
    is LocalProxyBean -> if (protocol == "tor") "Tor" else "Psiphon"
    is EnterpriseVpnBean -> if (protocol == "ikev2") "IKEv2" else "OpenConnect"
    else -> javaClass.simpleName.ifBlank { "UNKNOWN" }
}

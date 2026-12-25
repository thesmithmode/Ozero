package ru.ozero.enginescore

enum class EngineId(val displayName: String, val isStub: Boolean) {
    BYEDPI(displayName = "ByeDPI", isStub = false),
    URNETWORK(displayName = "URnetwork", isStub = false),
    WARP(displayName = "WARP", isStub = false),
    SINGBOX(displayName = "Sing-box", isStub = false),
    FPTN(displayName = "FPTN", isStub = false),
    OPERA(displayName = "Opera Proxy", isStub = false),
    MASQUE(displayName = "WARP 2 (MASQUE)", isStub = false),
    GFVPN(displayName = "gfVPN", isStub = false),
}

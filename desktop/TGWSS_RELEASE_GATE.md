# Desktop TGWSS release gate

Desktop TGWSS is intentionally visible but not selectable until the desktop runtime can own its full routing lifecycle. The current desktop adapter is not a runtime: `TelegramWssDesktopEngine` accepts an already-running `warpSocksPort` and an injected `directSocketGuard`, but neither is supplied by `DesktopProxyEngineFactory` or a platform route provider.

## Concrete API blockers

Android's engine starts the WARP engine in proxy mode and receives a local SOCKS port. Its WARP runtime exposes TCP and UDP through that SOCKS endpoint. TGWSS owns the fallback relay, validates the WARP route before readiness, serializes start/stop, closes the proxy before stopping WARP, and stops WARP on startup failure. The direct WSS socket is protected with `VpnService.protect(socket)` before connect; DNS resolves against an Android `Network` that has `NET_CAPABILITY_NOT_VPN`.

Desktop WARP is a separate full-tunnel session, not an engine SOCKS service. `LinuxWarpSessionProvider.start` returns a Linux helper lease after creating an AmneziaWG interface and routes; `WindowsAmneziaWarpSessionProvider.start` returns the installed AmneziaWG/Wintun session after configuring route leases. Neither provider returns a TCP/UDP SOCKS endpoint. Starting TGWSS's own WARP tunnel alongside either session would create independent TUNs and is explicitly outside this design.

The Android protected-socket contract still has no integrated desktop implementation. A Linux helper-owned SOCKS CONNECT relay can create allowlisted Telegram sockets with `SO_MARK=438` before connect, but it is not wired into the TGWSS OkHttp transport or the engine lifecycle. `Socket.bind` alone only selects a local address and does not bypass the tunnel. On Windows, route configuration and the WFP egress guard protect the configured tunnel endpoint and owned routes; no API binds an individual TGWSS socket to the physical adapter. The current `directSocketGuard` function is only an injectable Boolean callback and has no production implementation.

Therefore, desktop cannot safely provide both required paths: Telegram WSS direct sockets must use the physical underlay, while non-WSS TCP/UDP must use a WARP SOCKS endpoint. A broad route exclusion for dynamic Telegram addresses is not a socket binding guarantee, and routing the WSS sockets through the full-tunnel WARP interface would recurse or violate the direct-WSS path. The adapter must fail closed until a single desktop runtime can provide a managed WARP SOCKS endpoint, platform-owned underlay socket steering, route ownership, and ordered cleanup.

## Release gate to remove

- Provide a desktop WARP SOCKS service that supports TCP `CONNECT` and UDP `ASSOCIATE` from the selected WARP slot without creating a second independent TUN.
- Integrate the Linux marked SOCKS relay into TGWSS's direct WSS transport and verify resolver handling, ownership, and cleanup on crashes, interface changes, and reconnects.
- Implement and verify equivalent Windows underlay routing for direct WSS sockets, with WFP/route lease ownership and recovery.
- Keep WARP fallback TCP/UDP in the SOCKS path, prove WSS sockets cannot recurse through the WARP tunnel, and prove failure cannot leak directly to the destination.
- Port Android lifecycle gates: WARP readiness before proxy readiness, cleanup after partial startup, proxy-before-WARP stop ordering, and no connected state until the SOCKS TCP/UDP path and WSS upgrade are ready.
- Add Linux and Windows integration tests for underlay and fallback routing, then enable TGWSS only after both pass in CI.

The Home chip stays visible and disabled, the preference allowlist excludes TGWSS, and `DesktopProxyEngineFactory` does not register it while this gate is open.

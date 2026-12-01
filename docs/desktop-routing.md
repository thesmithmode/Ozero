# Desktop traffic routing

Desktop routing supports system-wide VPN routing and an active `BYPASS_LAN` mode on Linux and Windows. The mode is stored in user preferences and applied to sing-box, WARP, FPTN, ByeDPI and the shared SOCKS tunnel runtime used by Opera, MASQUE and MasterDNS.

`BYPASS_LAN` mirrors Android's address policy: public IPv4 networks and, when the runtime has an IPv6 tunnel, public IPv6 `2000::/3` use the tunnel. Other IPv4 destinations use the host route. Linux installs higher-priority rules for those other ranges to consult the main table while retaining the unreachable default in Ozero's route table. Windows installs WFP protection for the route prefixes carried by the tunnel, so a missing tunnel route cannot fall back to physical egress; private/local destinations continue through the system route table. If no IPv6 tunnel is configured, public IPv6 egress remains blocked while local IPv6 ranges can use the host route.

The privileged Linux helper accepts LAN mode only with the fixed public-unicast prefix set and derives the complementary bypass rules itself. Windows' WFP guard records the route lease before changing routes and removes it with the route lease. Upstream tunnel endpoint exceptions remain exact host routes.

Windows CI currently exercises real HEV traffic through Wintun, but does not exercise sing-box Bridge traffic. Bridge requires an elevated WinDivert driver and rejects loopback or other addresses assigned to the local machine. The Windows job has no separate routed peer interface for a deterministic private endpoint, so a Bridge config check alone is not evidence of Windows Bridge traffic routing. A Windows Bridge traffic smoke needs an isolated peer on a separate routed interface; no public endpoint is used as a substitute.

Per-app allowlist and blocklist routing is still a separate backend task: it needs process-scoped traffic marking on Linux and application-identity filters on Windows, integrated with every tunnel runtime. Those modes are not selectable until that routing contract exists.

# Desktop traffic routing

Desktop routing supports system-wide VPN routing and an active `BYPASS_LAN` mode on Linux and Windows. The mode is stored in user preferences and applied to sing-box, WARP, FPTN, ByeDPI and the shared SOCKS tunnel runtime used by Opera, MASQUE and MasterDNS.

`BYPASS_LAN` mirrors Android's address policy: public IPv4 networks and, when the runtime has an IPv6 tunnel, public IPv6 `2000::/3` use the tunnel. Other IPv4 destinations use the host route. Linux installs higher-priority rules for those other ranges to consult the main table while retaining the unreachable default in Ozero's route table. Windows installs WFP protection for the route prefixes carried by the tunnel, so a missing tunnel route cannot fall back to physical egress; private/local destinations continue through the system route table. If no IPv6 tunnel is configured, public IPv6 egress remains blocked while local IPv6 ranges can use the host route.

The privileged Linux helper accepts LAN mode only with the fixed public-unicast prefix set and derives the complementary bypass rules itself. Windows' WFP guard records the route lease before changing routes and removes it with the route lease. Upstream tunnel endpoint exceptions remain exact host routes.

Before a route lease exists, domain-based upstream endpoints are resolved through HTTPS DNS at `cloudflare-dns.com` using pinned bootstrap addresses and normal TLS hostname verification. This bootstrap uses no system resolver or proxy fallback; inability to reach the DoH service or resolving a private split-horizon name blocks startup for profiles that use that domain. FPTN receives a numeric IPv4 endpoint and its native overlay rejects hostnames, so native startup cannot trigger plaintext DNS. Desktop Telegram WSS uses the same DoH resolver for Telegram hosts over a socket protected onto the physical uplink; Android Telegram WSS is unchanged.

Per-app allowlist and blocklist routing is still a separate backend task: it needs process-scoped traffic marking on Linux and application-identity filters on Windows, integrated with every tunnel runtime. Those modes are not selectable until that routing contract exists.

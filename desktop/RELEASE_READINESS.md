# Desktop engine readiness

This matrix records observed checks, not feature claims. Historical green evidence is from Desktop Packages run `47060856736` and CI run `47060856746` for PR #595 head `515ce975399f890201cae0a399e4b117eb30440b`. It does not certify the newer integration head `1aa7cf32a438471c05d65934aab511f80444ca4a`; its Desktop run `47066032074` is pending, and CI run `47066032286` failed during Maven Central HTTP 429 dependency resolution in `singbox-core`.

| Engine | Linux | Windows |
| --- | --- | --- |
| ByeDPI | **Passed, limited:** native artifact and Debian package; local ByeDPI→sing-box traffic and installed ByeDPI settings render smoke passed. Standalone bypass and public VPN egress are not verified. | **Passed, limited:** native artifact and Windows package; local ByeDPI→sing-box traffic passed. Standalone bypass and public VPN egress are not verified. |
| WARP | **Build passed; route safety only.** Native artifact and route preflight passed; WARP tunnel traffic, IPv4-only profile connection, and public egress are not verified. | **Build passed.** Native artifact and Windows package passed; installed WARP lifecycle/IPv4-only smoke and public egress are not verified by this run. |
| Sing-box | **Passed, limited:** native artifact and package passed; local traffic is covered only as the ByeDPI chain. Independent route and FakeIP traffic were not part of this run. | **Passed, limited:** native artifact and package passed; local traffic is covered only as the ByeDPI chain. Independent route and Bridge traffic were not part of this run. |
| FPTN | **Build/package passed; connection traffic not verified.** | **Build/package passed; connection traffic not verified.** |
| MasterDNS | **Build/package passed; connection traffic not verified.** | **Build/package passed; connection traffic not verified.** |
| MASQUE (WARP 2) | **Build/package passed; connection traffic not verified.** | **Build/package passed; connection traffic not verified.** |
| Opera Proxy | **Build/package passed; connection traffic not verified.** | **Build/package passed; connection traffic not verified.** |
| URnetwork | **SDK build/package passed; session traffic not verified.** | **SDK build/package passed; session traffic not verified.** |
| Telegram WSS | **Not verified** on the cited tree. | **Not verified** on the cited tree. |
| gfVPN | **Blocked:** no Desktop runtime. | **Blocked:** no Desktop runtime. |

Separate tunnel backend checks in run `47060856736`: local HEV traffic passed on Linux and Windows. These checks do not prove external VPN egress. The newer integration workflow adds independent Linux/Windows routing and traffic jobs; their results remain pending until that exact head completes CI.

The 95% Kotlin line and branch coverage requirement remains a final release gate. No Desktop coverage result in the cited runs proves that threshold.

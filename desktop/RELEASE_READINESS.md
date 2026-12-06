# Desktop engine readiness

## Current Linux follow-up (local, not a release candidate)

The current local follow-up was checked at commit `6c4146afb184de63c1b82467287f85750f622ee9` on branch `pc/linux-warp-auth-ui`. It is based on local PC work descended from `9240280f`; it has **not** been rebased onto the published PR #604 head `5075ac6cedf36cd2a3af13a0b1cb5e11ea21db3e`, pushed, or run in GitHub Actions. No fresh DEB was produced, and this work is not an installed Mint acceptance.

At this SHA, the privileged helper client discards a failed broker and sends a lease's exact UUID through a fresh broker when its caller stops after broker failure. The helper's existing stop path verifies the calling UID and lease journal, then uses the lease-specific cleanup handlers. The added isolated regression checks that a replacement broker stops only the recorded Ozero lease and leaves a different UID's record intact. `test_helper_session_broker`, `test_split_tunnel_routes`, and `test_singbox_tun_lease` passed together: 74 tests. `py_compile` and `git diff --check` passed. The added Kotlin broker-crash regression is **not run**: the local Gradle wrapper failed before Gradle startup because it could not create `/home/agent/.gradle/wrapper/dists/gradle-8.9-bin/...gradle-8.9-bin.zip.lck`.

Still open: Kotlin compile/test and fresh CI; a new Linux DEB; Mint install and real per-engine DNS/HTTPS traffic; actual helper-crash cleanup of kernel TUN, routes/rules, and DNS; ordinary stop, failure recovery, and reconnect on a real Linux host; handover of third-party tunnels that do not expose a safe NetworkManager API (including Karing); complete screen parity. Isolated tests and the prior CI evidence below do not prove these items.

This matrix records observed checks, not feature claims. Green evidence is Desktop Packages run `47069165289` and CI run `47069165175` for PC commit `f9370dc97c11d02787ee6b7648c03a6acd959a70`. GitHub compare confirms that commit has the same tree as merged PR #595 head `515ce975399f890201cae0a399e4b117eb30440b`. This does not certify integration head `1aa7cf32a438471c05d65934aab511f80444ca4a`: Desktop run `47066032074` has not completed and its Linux FakeIP Bridge smoke failed; CI run `47066032286` is green after rerunning only Maven Central HTTP 429 failures.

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

Separate tunnel backend checks in run `47069165289`: local HEV traffic passed on Linux and Windows. These checks do not prove external VPN egress. Commit `8e58d2413c63b7eaf067ecf52865e09740551171` adds independent routing, functional traffic, and package/install jobs, but that workflow version has not run in GitHub Actions yet.

The 95% Kotlin line and branch coverage requirement remains a final release gate. No Desktop coverage result in the cited runs proves that threshold.

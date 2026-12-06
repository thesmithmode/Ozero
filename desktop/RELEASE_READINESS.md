# Desktop engine readiness

## Linux helper handover recovery on PC #607

Code commit: `1d851a99aa92abc4dc7ebc84ad20b9dc09b3e861`, based exactly on published PC #606 head `c504117e860edfcb164800b2bdc7c738a0e8091b`. This is a PC child PR, not a release.

The helper now journals the UUID, type, and interface of the exact NetworkManager VPN/WireGuard profile before deactivation and reactivates that profile after failed Ozero route setup or after Ozero-owned route/DNS/process cleanup. It refuses to replace a different profile that becomes active on that interface and retains the Ozero lease if restoration cannot be confirmed. The HEV lease validator was also fixed: its body had been unreachable after the WARP validator returned, making valid HEV lease reads yield `None`.

On source files fetched at #606, the helper, route handover, WARP journal, HEV cleanup, and installed-helper contract suites passed: 89 tests. Python compilation passed. The repository wide local run on the earlier local tree had 8 environment errors; no sandbox restrictions were bypassed. The current commit has no Actions run or DEB at the time this note was added.

Mint acceptance remains open: install the fresh DEB, confirm the managed VPN handover and restoration on the real host, and test DNS/HTTPS through each engine plus connect failure, process/helper crash, Disconnect, route/rule/DNS cleanup, and reconnect. Karing or another tunnel without a supported NetworkManager/API control remains a safe refusal; it is not force stopped. No live egress or release readiness is claimed.

## Linux follow-up based on PC #604

Code is published as commit `41426071581d780c0932cdfaa8e92781a20461a8`, parent `5075ac6cedf36cd2a3af13a0b1cb5e11ea21db3e`, on a new PC child branch. The transfer kept the published `#604` tree and applied only the helper lease cleanup, safe NetworkManager handover, and recovery changes. No force update was used. GitHub Actions has not been run for this commit and it produced no DEB.

Local checks were run on the touched helper and test files fetched from `5075ac6`, with the changes applied to that exact snapshot. The targeted Python set passed 75 tests, including managed tunnel handover/refusal, route and TUN lease ordering, cleanup after child exit, and stop through a replacement broker while preserving another UID's lease. The Kotlin broker tests add checks that a replacement broker stops only the crashed lease and clears tracked orphan leases in reverse order before the next start. Kotlin compilation and tests were not run: the Gradle wrapper could not create its Gradle 8.9 cache lock in this environment, and `kotlinc`/`ktlint` are unavailable.

Recovery is exercised with isolated broker/state doubles; it does not prove live cleanup of processes, TUN devices, routes/rules, or DNS. The handover path only deactivates one uniquely identified active NetworkManager VPN/WireGuard profile through `nmcli`; unmanaged, ambiguous, or replaced tunnels fail safely without killing processes or changing their rules. Still open: fresh CI and DEB, Mint installation, real DNS/HTTPS egress and restore checks for each engine, live helper-crash cleanup/reconnect, and UI parity. This is not a release or Mint acceptance.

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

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

## Current local Linux follow-up (2026-12-06)

The current local PC child branch is `pc/linux-warp-auth-ui`, with source tree at `5737132bddf3b62f8fd77522ed97730e1c513d15` (parent `59c41971ef05e383508c13b7bf2b34091c12a1ad`, based on local `6d55174953acf4e3418c17864e41113bdb87453d`). This is not a published CI result, fresh DEB, or Mint acceptance.

Commit `59c41971` applies the #1045 Linux helper/Kotlin test fixes: denied authorization no longer triggers recovery for a lease that cannot exist, EOF exit-status inspection remains bounded to 250 ms and only handles EOF, fake helper processes no longer race a dead pipe writer, and tests assert the corrected ByeDPI selection and WARP cleanup contract. It also adds a regression for a ByeDPI child whose lease disappears before READY: cleanup targets only that child and an immediate retry can start. The WARP endpoint field now wraps instead of truncating.

Commit `5737132b` changes the Linux split-tunnel mode selector to the Android-style segmented presentation, removes the duplicated mode description, and reduces the fixed mode area from 420 dp to 220 dp so the routing-policy editor remains visible. A narrow-window Compose regression checks one description and visible routing rules. The pre-existing PC child tree also contains the WARP settings navigation, log-message layout, engine-error reset, Linux icon/WM_CLASS, and WARP handshake-failure presentation fixes; those have not been re-run as Compose tests in this environment.

On the current source tree, `python3 -m py_compile desktop/linux/ozero-net-helper`, `python3 -m unittest discover -s desktop/tests -p 'test_helper_session_broker.py'` (31 tests), `... -p 'test_warp_route_journal.py'` (8 tests), `... -p 'test_split_tunnel_routes.py'` (42 tests), and `git diff --check` passed. Kotlin compilation, Compose tests, and KtLint did not run: the wrapper had no local Gradle 8.9 distribution, and its download from `services.gradle.org` failed with `java.net.SocketException: Operation not permitted`. No workaround or wrapper/repository change was made.

Still open: no fresh DEB or CI run; no live Mint install or real DNS/HTTPS egress test; no proof of full traffic restoration after failure, application/helper crash, or Disconnect on an installed package. WARP helper READY confirms AmneziaWG peer handshake, not successful external DNS/HTTPS. Automatic handover is implemented only for an exact, verified NetworkManager-owned VPN profile. Unmanaged/non-NetworkManager tunnels, including the reported Karing case without a supported control interface, still fail safely; no foreign process, route, or rule is stopped or removed. The requested universal recognition/handover cannot be claimed until a supported owner API is established.

## Historical local snapshot (superseded by current follow-up above)

This evidence describes a previous local snapshot, commit `8e9a3f8a5c0a7a464ba7e70f5899e43ff1cb78aa` on `pc/linux-warp-auth-ui`, parent `c7636938aa0d7348c4a6c68674a0c754f3aac443`; it is not the current source tree. That snapshot was not based on published PR #606 head `c504117e860edfcb164800b2bdc7c738a0e8091b`, and had no GitHub Actions run or DEB.

That snapshot corrected two confirmed helper defects: `validate_hev_state` previously had its body after the WARP validator's return and therefore returned `None`; NetworkManager VPN profiles deactivated during Ozero route handover were not journalled or reactivated after failed startup, cleanup, or Disconnect. The helper recorded the exact validated profile UUID/type/device before deactivation, restored it only after Ozero's own routes/process/DNS cleanup, and retained the lease for retry if another VPN occupied that interface or the original profile could not be restored. Unmanaged profiles and foreign rules/processes were not modified. Regressions covered HEV lease identity, preflight rollback, orderly route removal before profile restoration, and safe refusal/retry.

On that historical tree, `python3 -m py_compile desktop/linux/ozero-net-helper` passed and the targeted helper/routing/WARP journal/HEV cleanup/installed-helper contract suites passed: 92 tests. The broader `python3 -m unittest discover -s desktop/tests -v` ran 324 tests; 316 passed and 8 errored because the restricted environment denied Unix/TCP sockets, lacked `fcntl.F_ADD_SEALS`, and exposed an `ip` symlink that failed the installed-path trust check. These environment errors were not bypassed. No Kotlin/Gradle or KtLint result is claimed for that snapshot.

At that time, published UI follow-up PR #606 was a separate child PR at `c504117e860edfcb164800b2bdc7c738a0e8091b`, stacked on PR #605. It contained the narrow WARP text wrap, duplicate split-mode description and error-card fixes, the #1042 KtLint layout changes, and the standalone health-RPC return marker. Compose/Kotlin compilation and KtLint remained unverified locally; no Actions run or DEB was visible for #606 at that check.

At that snapshot, the remaining work was to transplant it onto the then-current published PC child head, run CI and produce a fresh DEB, and test installation and real DNS/HTTPS on Mint. Those items are restated for the current tree in the section above.

## Previous local broker recovery snapshot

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

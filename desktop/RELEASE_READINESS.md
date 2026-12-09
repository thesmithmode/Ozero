# Desktop release readiness

Checked 2026-12-09 against published PC commit [`155455e62`](https://github.com/thesmithmode/Ozero/commit/155455e6297491cf066259c81b7f971f2968a92c). Its `Desktop packages` run [48191914916](https://github.com/thesmithmode/Ozero/actions/runs/48191914916) was queued at the latest check. Scoped checks on this PC revision passed ktlint, Detekt, and dedicated tests. This is a verification snapshot, not release approval.

## Current checklist

- **Local Linux helper checks — passed, scoped.** Candidate `37449f2` passed 699 Python helper tests (1 skipped) with 95% helper coverage. Relevant local Windows JVM compile, test, and lint checks also passed. This does not satisfy the Desktop Kotlin line/branch coverage gate or establish full Compose validation; see [Desktop integration gates](../docs/agents/desktop.md#desktop-integration-gates).
- **Linux routing and isolated traffic — passed.** PR #613 revision [`df3855aca`](https://github.com/thesmithmode/Ozero/commit/df3855aca) run [48189872203](https://github.com/thesmithmode/Ozero/actions/runs/48189872203) passed Linux routing and functional traffic smokes. PC commit [`89c91dca`](https://github.com/thesmithmode/Ozero/commit/89c91dca613f7a94f53b6fc8186383700b0bc682) run [48189836917](https://github.com/thesmithmode/Ozero/actions/runs/48189836917) also passed those jobs. These isolated checks do not prove public VPN egress.
- **Linux installed package — controlled acceptance passed.** PR #613 revision [`df3855aca`](https://github.com/thesmithmode/Ozero/commit/df3855aca) run [48189872203](https://github.com/thesmithmode/Ozero/actions/runs/48189872203) passed the Linux package job: Debian build/repack, installed launcher, lifecycle traffic/restoration, helper rollback, upgrade/removal, and purge. Installed route checks cover controlled IPv4 and IPv6 paths; they do not verify public IPv4/IPv6 DNS or HTTPS through Mint. The newer PC commit's package run [48191914916](https://github.com/thesmithmode/Ozero/actions/runs/48191914916) was queued. See [Linux acceptance scope](LINUX_ACCEPTANCE.md).
- **Windows installed package — build passed; installed smoke failed.** In PR #613 run [48189872203](https://github.com/thesmithmode/Ozero/actions/runs/48189872203), `windows-exe` built and staged the EXE and service package, but its installed lifecycle step failed. The restricted-token health RPC completed response decoding and correlation; a separate `--windows-package-smoke` process then exited 1 before the `package:health-verified` marker. [Artifact 16230588219](https://github.com/thesmithmode/Ozero/actions/runs/48189872203/artifacts/16230588219) corroborates the diagnostics. Win32 error 6 did not recur in the health RPC; the underlying second failure cause is not confirmed, so installed Windows acceptance has not passed.
- **Kotlin / Compose — full suite not green.** Run [48189872203](https://github.com/thesmithmode/Ozero/actions/runs/48189872203) failed the Desktop Kotlin/lint job on an unused import, fixed in published PC commit `2648e7ecf`. The latest full local suite reported 1,228 tests, 17 failed, and 8 skipped, with failures in Cloud Skiko/layout. Scoped checks on current PC `155455e62` passed ktlint, Detekt, and dedicated tests, but do not establish a full Compose pass or the Desktop Kotlin line/branch coverage gate; see [Desktop integration gates](../docs/agents/desktop.md#desktop-integration-gates).
- **Release acceptance — open.** No public Mint DNS/HTTPS egress over IPv4 or IPv6, successful Windows installed package smoke, or all-green full Kotlin/Compose result is established. Do not treat controlled installed routes as public VPN egress.

## Smoke code in the installed entrypoint

The current CI smoke switches are part of the installed desktop entrypoint. `--linux-package-smoke`, `--linux-installed-vpn-smoke`, and `--linux-bye-dpi-ui-smoke` run through the installed Debian launcher; `--windows-package-smoke` runs through the installed Windows executable. They verify installed behavior, so moving their implementations to a test-only source set would remove the code those checks exercise from the package. None is a dev-only smoke that can be extracted alone while preserving the current installed acceptance coverage.

Keep the installed package checks intact until a separate harness can exercise the installed application without bundling the full smoke implementations and their test seams. The ByeDPI render uses the production settings screen, and the Linux and Windows lifecycle checks exercise package-specific runtime paths. Treat P-01 as an architectural separation task across the CI launcher contract and smoke harnesses, not as a source-file move.

## Engine evidence matrix

“Isolated” means a test endpoint or network namespace; it is not public VPN egress. Shared routing or tunnel tests do not prove each engine's server connection.

| Engine | Linux | Windows | Live DNS/HTTPS through engine |
| --- | --- | --- | --- |
| WARP | First-connect and cancellation targeted tests pass; installed/live connection not established. | Package installed lifecycle failed after health RPC response decoding/correlation; separate `--windows-package-smoke` exited before `package:health-verified` in run [48189872203](https://github.com/thesmithmode/Ozero/actions/runs/48189872203). This does not establish a WARP runtime result. | Not verified |
| Sing-box | Installed `.deb` traffic smoke passed through HEV to a local SOCKS fixture. | Shared routing and functional smokes passed; no per-engine server connection established. | Not verified |
| ByeDPI | Package and shared smoke evidence does not establish standalone bypass traffic. | Shared smoke evidence does not establish standalone bypass traffic. | Not verified |
| FPTN | No per-engine connection evidence established. | No per-engine connection evidence established. | Not verified |
| MasterDNS | No per-engine connection evidence established. | No per-engine connection evidence established. | Not verified |
| MASQUE (WARP 2) | No per-engine connection evidence established. | No per-engine connection evidence established. | Not verified |
| Opera Proxy | No per-engine connection evidence established. | No per-engine connection evidence established. | Not verified |
| URnetwork | No per-engine connection evidence established. | No per-engine connection evidence established. | Not verified |
| Telegram WSS | No per-engine connection evidence established. | Shared functional smoke is not a per-engine live VPN result. | Not verified |
| gfVPN | Desktop runtime unavailable. | Desktop runtime unavailable. | Not available |

## Remaining checks

1. Observe PC `Desktop packages` run [48191914916](https://github.com/thesmithmode/Ozero/actions/runs/48191914916) and record its installed Linux result.
2. Diagnose the `--windows-package-smoke` exit, then pass the PR #613 installed Windows lifecycle smoke on the fixed current tree.
3. Run live Mint DNS and HTTPS acceptance; record public IPv4 and IPv6 egress separately.
4. Obtain post-fix full Kotlin/Compose validation and meet the Desktop Kotlin 95% line and branch coverage gate before a release decision.

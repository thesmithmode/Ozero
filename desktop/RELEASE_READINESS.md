# Desktop release readiness

Status for PC `8aafa66ba` (2026-12-08). This is a verification summary, not a release approval.

## Current status

- **Linux isolated package path: passed, limited.** Desktop Packages run [48153202232](https://github.com/thesmithmode/Ozero/actions/runs/48153202232) installed the built `.deb`; routing and functional smokes passed. The installed traffic smoke exercises Sing-box/HEV through an isolated local SOCKS fixture, including HTTP and DNS requests, reconnect, and cleanup. It does not reach a public resolver or VPN server. See [Linux acceptance scope](LINUX_ACCEPTANCE.md).
- **Windows isolated smokes: passed, limited.** Routing and functional traffic smokes passed in run [48153202232](https://github.com/thesmithmode/Ozero/actions/runs/48153202232). The `windows-exe` installed limited-token smoke failed. The Windows fix under [PR #613](https://github.com/thesmithmode/Ozero/pull/613) has not been validated in this evidence.
- **Kotlin checks: mixed.** Desktop Detekt passed on the current local PC tree; it was failing in run 48153202232. WARP first-connect and startup-cancellation targeted tests pass, but do not establish a live connection. The local full Compose UI test run failed. No current all-green Kotlin/Compose result is established here.
- **Coverage: release gate open.** The required final scope remains at least 95% line and branch coverage. That threshold has not been achieved; an interim no-regression result does not satisfy the release gate. See [Desktop integration gates](../docs/agents/desktop.md#desktop-integration-gates).
- **Live acceptance and release: not verified.** No evidence here verifies public DNS and HTTPS through a live VPN, live Mint acceptance, or a releasable desktop build. Do not infer those from isolated traffic, a READY state, or a peer handshake.

The available environment could not query GitHub Actions for a run on current PC, so run 48153202232 is a baseline result, not a claim about newer CI. Check the current PC runs and PR #613 before treating these states as current CI outcomes.

## Smoke code in the installed entrypoint

The current CI smoke switches are part of the installed desktop entrypoint. `--linux-package-smoke`, `--linux-installed-vpn-smoke`, and `--linux-bye-dpi-ui-smoke` run through the installed Debian launcher; `--windows-package-smoke` runs through the installed Windows executable. They verify installed behavior, so moving their implementations to a test-only source set would remove the code those checks exercise from the package. No one of these switches is a dev-only smoke that can be extracted alone while preserving the current installed acceptance coverage.

Keep the installed package checks intact until a separate harness can exercise the installed application without bundling the full smoke implementations and their test seams. In particular, the ByeDPI render uses the production settings screen, and the Linux and Windows lifecycle checks exercise package-specific runtime paths. Treat P-01 as an architectural separation task across the CI launcher contract and smoke harnesses, not as a source-file move.

## Engine evidence matrix

“Isolated” means a test endpoint or network namespace; it is not public VPN egress. Shared routing or tunnel tests do not prove each engine's server connection.

| Engine | Linux | Windows | Live DNS/HTTPS through engine |
| --- | --- | --- | --- |
| WARP | First-connect and cancellation targeted tests pass; installed/live connection not established. | Installed limited-token smoke failed in run 48153202232; PR #613 fix unvalidated. | Not verified |
| Sing-box | Installed `.deb` traffic smoke passed through HEV to a local SOCKS fixture. | Shared routing/functional smokes passed; no per-engine server connection established. | Not verified |
| ByeDPI | Package and shared smoke evidence does not establish standalone bypass traffic. | Shared smoke evidence does not establish standalone bypass traffic. | Not verified |
| FPTN | No per-engine connection evidence established. | No per-engine connection evidence established. | Not verified |
| MasterDNS | No per-engine connection evidence established. | No per-engine connection evidence established. | Not verified |
| MASQUE (WARP 2) | No per-engine connection evidence established. | No per-engine connection evidence established. | Not verified |
| Opera Proxy | No per-engine connection evidence established. | No per-engine connection evidence established. | Not verified |
| URnetwork | No per-engine connection evidence established. | No per-engine connection evidence established. | Not verified |
| Telegram WSS | No per-engine connection evidence established. | Shared functional smoke is not a per-engine live VPN result. | Not verified |
| gfVPN | Desktop runtime unavailable. | Desktop runtime unavailable. | Not available |

## Remaining release verification

1. Recheck current PC Actions and validate the Windows limited-token install/start path after PR #613 is integrated; require the installed package smoke to pass.
2. Produce a fresh Linux package and complete live Mint checks: connect, DNS and HTTPS through supported engines, IPv4/IPv6 where supported, cancellation/failure recovery, disconnect cleanup, and reconnect.
3. Complete Windows installed-client and broker/service lifecycle checks on the current tree, including recovery and cleanup; keep these separate from routing-only smokes.
4. Pass final Desktop Kotlin coverage at 95% lines and branches, and obtain a successful current full Kotlin/Compose validation.
5. Record source SHA, package hashes, and results for each platform before making a release decision.

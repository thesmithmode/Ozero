# Desktop release readiness

Checked 2026-12-08 against PC integration commit [`c51af9a2c`](https://github.com/thesmithmode/Ozero/commit/c51af9a2cc7a99bcf7f05448aec2652e004cae95). Latest local combined evidence candidate: `37449f2` (short SHA). This is a verification snapshot, not release approval.

## Current checklist

- **Linux installed package — partially verified.** Historical baseline run [48153202232](https://github.com/thesmithmode/Ozero/actions/runs/48153202232) passed installed `.deb` checks. Newer PR #613 run [48178538021](https://github.com/thesmithmode/Ozero/actions/runs/48178538021) confirmed package upgrade/remove and isolated traffic checks. Isolated traffic uses a local SOCKS fixture; public VPN egress and live Mint acceptance remain unverified. See [Linux acceptance scope](LINUX_ACCEPTANCE.md).
- **Windows installed package — not verified.** Run [48178538021](https://github.com/thesmithmode/Ozero/actions/runs/48178538021) built the EXE, but installed smoke stopped at `OpenThreadToken` with Win32 error 6. The fix in commit [`8aeeff1db`](https://github.com/thesmithmode/Ozero/commit/8aeeff1db) was followed by run [48187088933](https://github.com/thesmithmode/Ozero/actions/runs/48187088933); two shared UI tests blocked the workflow before Windows installed smoke ran. No successful Windows installed smoke is established.
- **Kotlin / lint — partial.** Run [48178538021](https://github.com/thesmithmode/Ozero/actions/runs/48178538021) confirmed Kotlin and lint checks. Relevant local Windows JVM compile, test, and lint checks passed. The latest validation flow is addressing two shared UI test failures; there is no current all-green full Kotlin/Compose result.
- **Linux helper tests / coverage — passed locally, scoped.** Candidate `37449f2` passed 699 Python helper tests (1 skipped) with 95% helper coverage. This does not establish the Desktop Kotlin line and branch coverage gate of 95%; see [Desktop integration gates](../docs/agents/desktop.md#desktop-integration-gates).
- **Release acceptance — open.** No public Mint DNS/HTTPS egress result, successful current Windows installed smoke, or complete current Kotlin/Compose validation is established. Do not treat isolated traffic, a build, or these partial checks as release readiness.

## Evidence and scope

Run [48153202232](https://github.com/thesmithmode/Ozero/actions/runs/48153202232) is historical Linux installed-package baseline evidence. Runs [48178538021](https://github.com/thesmithmode/Ozero/actions/runs/48178538021) and [48187088933](https://github.com/thesmithmode/Ozero/actions/runs/48187088933) are the newer PR #613 evidence described above. These results cover distinct checkpoints; none proves end-to-end public VPN egress or a releasable build.

Installed-package smoke checks remain part of the packaged desktop entrypoint: Linux launcher switches exercise installed package/runtime behavior, and the Windows package switch exercises the installed executable. Keep those checks intact until a separate installed-app harness replaces their coverage. The ByeDPI render uses the production settings screen, and lifecycle checks exercise package-specific paths; extracting smoke implementations alone would remove the current installed acceptance coverage.

## Remaining checks

1. Resolve the two shared UI test failures and rerun the Windows installed smoke on the fixed current tree.
2. Complete a live Mint run with public DNS and HTTPS through supported engines, then record the supported IPv4/IPv6, recovery, disconnect, and reconnect results.
3. Complete current Kotlin/Compose validation and meet the Desktop Kotlin 95% line and branch coverage gate.
4. Record the exact source SHA and package hashes alongside each platform's results before making a release decision.

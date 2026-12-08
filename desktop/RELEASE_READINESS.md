# Desktop release readiness

Checked 2026-12-08 against published PC commit [`2648e7ecf`](https://github.com/thesmithmode/Ozero/commit/2648e7ecf0b90f0242f31a0ea4a2546acd5849bf). The `Desktop packages` run for this commit, [48190228722](https://github.com/thesmithmode/Ozero/actions/runs/48190228722), was pending at the latest check. Latest local combined evidence candidate: `37449f2`. This is a verification snapshot, not release approval.

## Current checklist

- **Local Linux helper checks — passed, scoped.** Candidate `37449f2` passed 699 Python helper tests (1 skipped) with 95% helper coverage. Relevant local Windows JVM compile, test, and lint checks also passed. This does not satisfy the Desktop Kotlin line/branch coverage gate or establish full Compose validation; see [Desktop integration gates](../docs/agents/desktop.md#desktop-integration-gates).
- **Linux routing and isolated traffic — passed.** PR #613 revision [`df3855aca`](https://github.com/thesmithmode/Ozero/commit/df3855aca) run [48189872203](https://github.com/thesmithmode/Ozero/actions/runs/48189872203) passed Linux routing and functional traffic smokes. PC commit [`89c91dca`](https://github.com/thesmithmode/Ozero/commit/89c91dca613f7a94f53b6fc8186383700b0bc682) run [48189836917](https://github.com/thesmithmode/Ozero/actions/runs/48189836917) also passed those jobs. These isolated checks do not prove public VPN egress.
- **Linux installed package — controlled acceptance passed.** PR #613 revision [`df3855aca`](https://github.com/thesmithmode/Ozero/commit/df3855aca) run [48189872203](https://github.com/thesmithmode/Ozero/actions/runs/48189872203) passed the Linux package job: Debian build/repack, installed launcher, lifecycle traffic/restoration, helper rollback, upgrade/removal, and purge. The installed route checks cover controlled IPv4 and IPv6 paths. This does not verify public IPv4/IPv6 DNS or HTTPS through Mint. The newer PC commit's package run [48190228722](https://github.com/thesmithmode/Ozero/actions/runs/48190228722) was pending at the latest check. See [Linux acceptance scope](LINUX_ACCEPTANCE.md).
- **Windows installed package — pending.** Run [48189872203](https://github.com/thesmithmode/Ozero/actions/runs/48189872203) on PR revision `df3855aca` had not completed `windows-exe` build and had not reached the installed smoke. An earlier installed smoke failed at `OpenThreadToken` (Win32 6) in run [48178538021](https://github.com/thesmithmode/Ozero/actions/runs/48178538021); no successful current Windows installed smoke is established.
- **Kotlin / Compose — pending post-fix evidence.** Run [48189872203](https://github.com/thesmithmode/Ozero/actions/runs/48189872203) failed the Desktop Kotlin/lint job on an unused import. That import is fixed in published PC commit `2648e7ecf`, but there was no post-fix Desktop Kotlin/Compose result in the latest observed run. Local relevant Windows JVM checks passed; they do not establish full Kotlin/Compose validation.
- **Release acceptance — open.** No public Mint DNS/HTTPS egress over IPv4 or IPv6, successful current Windows installed smoke, or post-fix all-green Kotlin/Compose result is established. Do not treat controlled installed routes as public VPN egress.

## Remaining checks

1. Observe PC `Desktop packages` run [48190228722](https://github.com/thesmithmode/Ozero/actions/runs/48190228722) and record its installed Linux result.
2. Complete the PR #613 Windows installed lifecycle smoke and record its outcome on the fixed current tree.
3. Run live Mint DNS and HTTPS acceptance; record public IPv4 and IPv6 egress separately.
4. Obtain post-fix full Kotlin/Compose validation and meet the Desktop Kotlin 95% line and branch coverage gate before a release decision.

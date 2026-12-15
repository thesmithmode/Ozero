# Release status

Status checked: 2026-12-15 against `PC` commit `1d7d8edd12bf9626b9e3e69ffe8e647b7138ca34`. Desktop CI run [49458345689](https://github.com/thesmithmode/Ozero/actions/runs/49458345689) was pending at the time of this check; its final result and artifacts are not confirmed here. This page is a snapshot, not a release schedule or promise. Check the linked run and [public Releases page](https://github.com/thesmithmode/Ozero/releases) for current evidence.

## Android

The `v*` tags and pushes to `main` trigger the [Release workflow](../.github/workflows/release.yml), which builds Android APK artifacts. A trigger or green build alone does not establish that an artifact was published: confirm the completed run and assets on GitHub Releases. Installation is manual; the app has no in-app APK updater. Release builds require signing configuration and prepared native dependencies; see [build instructions](build.md).

## Desktop preview

The `PC` branch contains an experimental Compose Desktop shell. Its [desktop workflow](../.github/workflows/desktop.yml) builds Windows x64 `.exe` and Linux x86_64 `.deb` packages in CI. These artifacts are not a declared desktop product release. Linux Mint acceptance and support for other Windows client versions are unverified. See [desktop support limits](../desktop/SUPPORT.md).

The workflow defines a Debian package smoke matrix for Ubuntu 22.04, Ubuntu 24.04, and Debian 12. The Ubuntu 24.04 and Debian 12 jobs run only if the primary `linux-deb` job succeeds. This matrix definition is not evidence that those jobs passed; check the specific CI run. The Linux update mechanism remains design-only: no automatic publishing or update repository is provided ([design](../desktop/linux/UPDATES.md)).

## Known open release blockers (non-exhaustive)

- The desktop CI run cited above was pending at the time of review; platform jobs and artifacts remain unverified until it completes.
- Desktop remains an experimental preview; Linux Mint and real desktop acceptance have not been completed.
- No automatic Linux update channel or repository is deployed.
- Android release assets and signing requirements must be checked on the actual release run; this status page does not certify a new Android release.

CI status applies to the exact commit and jobs shown in a run. A push, trigger, or passing subset does not establish that all platforms or release requirements passed. Recheck this snapshot against current CI before making release claims.

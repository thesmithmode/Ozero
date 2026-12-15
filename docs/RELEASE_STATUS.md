# Release status

This page describes what the repository currently supports. It is not a release schedule or a promise that a build is ready to publish. Check the linked workflow runs and the [public Releases page](https://github.com/thesmithmode/Ozero/releases) for current artifacts.

## Android

The `v*` tags and pushes to `main` trigger the [Release workflow](../.github/workflows/release.yml), which builds Android APK artifacts. A workflow trigger or green build does not by itself mean an artifact has been published: confirm the completed run and its release assets on GitHub Releases. Installation is manual; the app has no in-app APK updater. Signing configuration and prepared native dependencies are required for release builds; see [build instructions](build.md).

## Desktop preview

The `PC` branch contains an experimental Compose Desktop shell. Its [desktop workflow](../.github/workflows/desktop.yml) builds Windows x64 `.exe` and Linux x86_64 `.deb` packages in CI. These artifacts are not a declared desktop product release. Linux package automation uses Ubuntu 22.04; compatibility with other distributions and Linux Mint acceptance remain unverified. Windows Server 2022 is the CI runner, not a claim of supported Windows client versions. See [desktop support limits](../desktop/SUPPORT.md).

The Linux update mechanism is a design document only: no automatic publishing or update repository is currently provided. See [Linux update design](../desktop/linux/UPDATES.md).

## What CI tells you

CI status applies to the specific commit and jobs shown in its run. A push, workflow trigger, or passing subset of jobs does not establish that all platforms or release requirements have passed. Review the exact run, artifacts, and publication state before describing a release as available.

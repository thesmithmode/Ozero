# Desktop Android parity audit

Baseline: `PC` at `b8753481` (2026-12-04). This audit records user-visible and engine-level differences found by comparing Android and Desktop sources. `gfVPN` remains deferred per current scope.

## Confirmed functional gaps

### First-run onboarding

Android gates the app through a persisted first-run onboarding flow with SIMPLE/EXPERT mode and language selection (`app/src/main/java/ru/ozero/app/ui/onboarding/OnboardingScreen.kt`, `OnboardingViewModel.kt`, `FirstRunBootstrap.kt`, `ui/launcher/OnboardingGate.kt`). Desktop starts directly in its pages (`desktop/src/main/kotlin/ru/ozero/desktop/Main.kt`) and has no equivalent first-run gate.

Implementation: add persisted first-run state and a welcome flow before home, with mode and language choices. Preserve existing settings for upgrades. Verify fresh install, completed onboarding, and saved choices across restart.

### Expert home connection details

Android expert home presents tunnel health, external IP/country/exit-node details, kill-switch state, and traffic mode (`app/src/main/java/ru/ozero/app/ui/MainScreen.kt`, especially `ExpertMainState` and `ExpertMainContent`). Desktop home currently displays connection state, proxy endpoint and live traffic, but omits those status details (`desktop/src/main/kotlin/ru/ozero/desktop/DesktopHomeScreen.kt`, `HomeConnectionControls`).

Implementation: expose available health, kill-switch and egress-IP state through desktop home state; render refreshable IP/exit information and degraded/kill-switch indicators. Confirm which traffic-mode concepts apply to desktop before adding a mode label; do not imply Android TUN/proxy modes where desktop exposes split routing instead. Verify loading, success, error, degraded, active kill-switch, and refresh behavior.

## Capability discrepancy to resolve

Android has a registered gfVPN engine, settings for availability/basic/split-tunnel/advanced options, and an idle-only settings view model (`engine-gfvpn/src/main/java/ru/ozero/enginegfvpn/GfVpnEngine.kt`; `app/src/main/java/ru/ozero/app/ui/settings/engines/GfVpnSettingsScreen.kt` and `GfVpnSettingsViewModel.kt`). Desktop declares `GFVPN` in shared engine IDs, but its runtime support is explicitly unavailable and no Windows/Linux SDK/API integration exists (`desktop/src/main/kotlin/ru/ozero/desktop/engines/gfvpn/GfVpnDesktopRuntimeSupport.kt`).

This remains deferred. Before enabling it, obtain a supported x64 vendor SDK/API and implement credential-safe lifecycle integration. Keep capability disabled until then; any future implementation needs start/stop/cancel/auth/captcha/network-change and cleanup tests, plus proof credentials never enter argv or logs.

## Areas not reported as missing

FPTN has a desktop TUN connection and import/select/SNI/connect controls (`desktop/src/main/kotlin/ru/ozero/desktop/engines/fptn/FptnDesktopConnection.kt` and `settings/FptnDesktopSettingsScreen.kt`). A separate token-parser capability declaration appears to describe a token-parse-only path; verify its callers and tests before treating it as a product parity gap.

## Suggested order

1. Add first-run onboarding with persistence and migration-safe defaults.
2. Add expert-home health, kill-switch, and egress details using existing desktop services.
3. Resolve the FPTN capability declaration inconsistency with targeted tests.
4. Revisit gfVPN only after supported desktop vendor integration becomes available.

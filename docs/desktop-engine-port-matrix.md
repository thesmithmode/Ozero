# Desktop engine port matrix

Scope checked against the current Android root build and `docs/architecture.md`. The desktop preview is a separate Compose app; none of the engines is wired to it yet. Sharing Kotlin source does not make an Android `VpnService`, TUN descriptor, Android Keystore, JNI library, or Android SDK dependency available on Linux/Windows.

| Engine/module | Source/runtime today | Linux desktop work | Windows desktop work |
|---|---|---|---|
| ByeDPI (`engine-byedpi`) | Kotlin orchestration plus pinned JNI/native Android binary and Android VPN lifecycle | Build/ship a Linux native backend; adapt socket protection and TUN/proxy attachment; test native ABI | Build/ship Windows backend; use Wintun or proxy route; replace JNI and Android socket protection |
| URnetwork (`engine-urnetwork`) | Kotlin bridge around SDK `DeviceLocal`/`IoLoop`; packets flow through Android TUN | Obtain/build supported Linux SDK/runtime; replace Android TUN FD and service lifecycle | Obtain/build Windows SDK/runtime and Wintun adapter; replace Android service/FD lifecycle |
| WARP (`engine-warp`) | Go/AWG runtime shipped as Android `.so` assets; Android Keystore config | Build Go/AWG for supported Linux architectures; implement Linux TUN and secret storage | Build Go/AWG for Windows; implement Wintun, service/driver install and Windows secret storage |
| MASQUE (`engine-masque`) | usque subprocess with SOCKS5; profile storage uses Android-backed encryption | Portable subprocess looks promising; package Linux usque and connect a Linux TUN/proxy adapter | Package Windows usque and connect Wintun/proxy adapter; replace Android secret store |
| MasterDNS (`engine-masterdns`) | Native client subprocess | Verify/build Linux binary, CLI/process lifecycle, DNS and tunnel integration | Verify/build Windows binary, process lifecycle, DNS and Wintun/proxy integration |
| FPTN (`engine-fptn`) | Kotlin HTTPS/WebSocket wrapper plus JNI native library | Build native FPTN for Linux and replace JNI/Android socket protection | Build native FPTN for Windows and replace JNI/Android socket protection |
| sing-box (`engine-singbox`, `singbox-* `) | libbox process/runtime and Android service isolation | Build/ship libbox for Linux; implement process supervision, TUN and OS routing | Build/ship libbox for Windows; Wintun/service integration and process supervision |
| Opera (`engine-opera`) | Pinned ARM64 subprocess; TUN path uses libbox in Android process | ARM64-only subprocess is insufficient for general Linux; build supported binaries and port TUN/DNS setup | Build Windows runtime and port TUN/DNS setup; current Android process model does not apply |
| Telegram WSS (`engine-tgwss`) | Kotlin TLS WebSocket transport and WARP SOCKS fallback | Reuse protocol logic only after extracting Android dependencies; needs desktop SOCKS/TUN routing and WARP backend | Same, plus Windows SOCKS/TUN/WARP backend |
| gfVPN (`engine-gfvpn`) | Embedded runtime in Android process with UID-scoped native TUN adapter | Build a Linux runtime and replace Android UID/TUN adapter with Linux interface/routing integration | Build a Windows runtime and replace Android UID/TUN adapter with Wintun/service integration |

## Shared prerequisites

1. Extract platform-neutral engine configuration, protocol, and orchestration contracts from Android modules into JVM modules. Audit transitive dependencies; current Android modules are not desktop-ready just because sources are Kotlin.
2. Define explicit Linux and Windows tunnel backends, permissions/elevation, DNS, route cleanup, crash recovery, and safe shutdown. The current app relies on Android `VpnService` and TUN APIs.
3. Create per-OS native build and packaging pipelines for every runtime above, with architecture support and license/provenance review.
4. Replace Android Keystore and Android DataStore with OS-appropriate secret/config storage.
5. Port UI/settings persistence and verify each engine with real traffic tests on both OSes. A successful desktop package build is not VPN functionality.

## Readiness

No current engine has demonstrated Linux or Windows end-to-end support in this repository. MASQUE and MasterDNS have subprocess boundaries that may make them comparatively easier to port; that is a prioritization hypothesis, not proven compatibility. Do not enable the desktop Connect button until an OS tunnel backend and at least one complete engine path are integrated and verified.

# Android runtime contracts

Each engine has its own `engine-*` Gradle module and implements `EnginePlugin.start(config, upstream)`. Shared VPN logic consumes the plugin contract. Engine settings and dependency injection live in `app/`. A single-engine connection is a chain of length one.

## Native libraries

- Load native libraries lazily through `loadOnce()`. Avoid eager initialization in application and companion initializers. The guarded WARP process initialization is an exception.
- AmneziaWG runs in `:engine_warp`; URnetwork uses the main process. Adaptive VPN loads its runtime through a classloader in `:engine_gfvpn`. Keep incompatible Go runtimes isolated.
- Load `libhev-socks5-tunnel` on the main thread before launching the service scope. Build with `APP_CFLAGS=-DPKGNAME=hev`. The `hev.TProxyService` JNI contract includes start, stop and stats methods.
- ByeDPI command mode passes trimmed arguments verbatim. Force-close the proxy before joining the job. The native shutdown path uses a separate file descriptor.
- MasterDNS launches `libmdnsvpn.so` with `ProcessBuilder`. In SOCKS mode it receives the upstream SOCKS URL. In full-tunnel mode it inherits the application UID routing.

## Diagnostics and packaging

Persistent warnings and errors are reserved for critical failures and native checkpoints. Avoid persistent success logs. Release builds produce one arm64-v8a APK with R8 shrinking enabled. The x86_64 soak variant requires matching native artifacts. Supported locale tags are defined in `LocaleApplier.SUPPORTED_TAGS`.

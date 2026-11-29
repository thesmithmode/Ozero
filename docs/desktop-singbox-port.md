# Desktop sing-box port blocker

The existing sing-box configuration pipeline is a useful reuse candidate, but this repository does not currently contain a desktop runtime that can be wired into the Compose Desktop preview.

## Reusable pieces

- `singbox-fmt` and `singbox-config` contain Kotlin profile parsing and configuration generation.
- `engine-singbox` contains app integration and engine behavior, but depends on `common-vpn`, Android-backed storage/DI, and the existing native bridge.
- `singbox-core` has JNI declarations/stubs; the expected native library directory has no desktop binaries.

## Required work

- Build or obtain libbox bindings for each supported desktop architecture (Windows and Linux); Android artifacts cannot be loaded as desktop libraries.
- Replace Android service and `ParcelFileDescriptor` lifecycle in `singbox-process` with a desktop process/TUN lifecycle.
- Implement platform TUN creation, routing, DNS, permissions, shutdown, and socket protection.
- Provide desktop persistence and dependency wiring for profiles/configuration.

No code was added under the sing-box desktop runtime path because a stub would imply engine support without a working native runtime or tunnel. Keep the desktop connect action disabled until these pieces exist.
# Linux tunnel port blocker

No functional Linux VPN tunnel adapter can be connected to the current desktop shell yet. The Android runtime obtains its TUN file descriptor from `android.net.VpnService`; desktop code has no Linux interface manager, packet router, or runtime contract. The repository also contains no Linux build of the engine native libraries: the checked native assets are Android-specific, and WARP's bundled Go libraries are ARM64 Android binaries.

A working implementation needs a Linux TUN device backend (with explicit privilege setup), packet forwarding, and Linux builds or ports for each engine. Until those exist, the desktop app must report VPN unavailable and must not show a connected state.

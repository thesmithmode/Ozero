# ByeDPI desktop runtime

This stager pins upstream `hufrea/byedpi` v0.17.3 at commit `7efde1b1296eaaa187b70e951894dde17527489c` and verifies the MIT license against that commit. Windows x64 uses the official release archive with pinned size and SHA-256. Linux x86_64 builds from the pinned source and applies `ciadpi-socket-mark.patch`, which sets `SO_MARK=438` on outbound TCP and UDP sockets. The Linux build is required for the route helper's fwmark policy; if marking fails, the socket creation fails closed.

The Linux CI build runs on `ubuntu-22.04` and uses the runner-provided `cc` and GNU Make. Their exact versions are not pinned; this is recorded in `manifest.json` as a toolchain reproducibility limitation.

The Linux Debian package installs that patched executable root-owned at `/usr/libexec/ozero/ciadpi`. The privileged helper starts it as the caller with only `CAP_NET_ADMIN`, validates the runtime request and argument allowlist, and owns its process through a lease. The Java adapter verifies that the staged JAR executable matches the installed executable before requesting startup. `--no-domain` is forced so CIADPI does not resolve arbitrary SOCKS domain requests through unmarked resolver sockets; HEV supplies numeric packet destinations.

Run `python3 desktop/scripts/native/byedpi/stage.py` to stage both runtimes. Use `--target linux-x86_64` or `--target windows-x86_64` to stage one. Python 3's standard library is sufficient.

Upstream describes `ciadpi` as a local SOCKS proxy. The Linux adapter connects it to the existing HEV SOCKS tunnel and marks its outbound sockets for the underlay route. Windows full-tunnel availability remains disabled until a process-scoped WFP path can safely protect CIADPI's arbitrary destination sockets.

The Android source lock currently points to the newer upstream commit `ba532298de7b28cfe854aea83d061369d13ca290`. This desktop runtime is pinned to the latest published upstream release and should be reviewed when that source pin or upstream release changes.

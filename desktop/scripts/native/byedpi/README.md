# ByeDPI desktop runtime

This stager pins the upstream `v0.17.3` release at commit `7efde1b1296eaaa187b70e951894dde17527489c`. It downloads the official Linux x86_64 and Windows x64 archives, checks each archive's published size and SHA-256 digest, and copies only `ciadpi-x86_64` or `ciadpi.exe` plus the MIT license into `desktop/src/main/resources/native/byedpi/`.

Run `python3 desktop/scripts/native/byedpi/stage.py` to stage both runtimes. Use `--target linux-x86_64` or `--target windows-x86_64` to stage one. Python 3's standard library is sufficient.

Upstream describes `ciadpi` as a local SOCKS proxy. Staging these executables does not create a system VPN or packet tunnel; the desktop app still needs to route application traffic through its SOCKS endpoint or supply a separate TUN/Wintun integration.

The Android source lock currently points to the newer upstream commit `ba532298de7b28cfe854aea83d061369d13ca290`. This desktop runtime is pinned to the latest published upstream release and should be reviewed when that source pin or upstream release changes.

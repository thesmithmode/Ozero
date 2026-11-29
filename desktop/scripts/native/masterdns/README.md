# MasterDnsVPN desktop runtime

The Android engine is not a desktop executable. The current Ozero lock pins only `libmdnsvpn-arm64-v8a.so` from MasterDnsVPN source commit `27c7e11ce9eb51d7db36b34188502e524a3184db`; Ozero's `scripts/build-masterdns-binary.sh` also builds only Linux ARM64. Neither artifact can run on Linux x86_64 or Windows x64.

Desktop CLI assets are available from upstream release `v2026.11.18.210322-7198b45`, source commit `7198b45b86c7def2e226e41bcca3eca8ca2ea502`. GitHub reports the commit signature as verified. Upstream's build matrix explicitly builds and smoke-tests Linux/amd64 and Windows/amd64 with `CGO_ENABLED=0`; the source pins Go 1.25.0. The upstream README lists Linux AMD64 for Ubuntu 22.04+/Debian 12+ and Windows AMD64 for Windows 10/11.

| Target | Pinned release archive | Size | SHA-256 |
| --- | --- | ---: | --- |
| Linux x86_64 | [MasterDnsVPN_Client_Linux_AMD64.zip](https://github.com/masterking32/MasterDnsVPN/releases/download/v2026.11.18.210322-7198b45/MasterDnsVPN_Client_Linux_AMD64.zip) | 4,201,115 | `af45909481dad215eb670e2d3119599c39908b38555004b5f9ef47a2acce64d3` |
| Windows x64 | [MasterDnsVPN_Client_Windows_AMD64.zip](https://github.com/masterking32/MasterDnsVPN/releases/download/v2026.11.18.210322-7198b45/MasterDnsVPN_Client_Windows_AMD64.zip) | 4,679,183 | `168b6a3f88d49b7bb4856069c95cf2c487637e4123526a616f28e7958ea315ad` |

The hashes and sizes match the GitHub Release API asset metadata checked on 2026-11-29. GitHub does not mark this release immutable, so `manifest.json` pins both asset digests and the source commit. `stage.py` verifies archive size and SHA-256, extracts only the expected client executable, and downloads the MIT license file from the pinned commit after checking its Git blob ID. It writes resources to `desktop/src/main/resources/native/masterdns/<target>`; it does not build the application or add runtime binaries to the source tree until explicitly run.

The upstream client exposes a local SOCKS proxy, defaulting to `127.0.0.1:18000`; its README tells users to configure apps to use that proxy. It is not a TUN implementation. Desktop-wide routing still needs the desktop tunnel layer to consume the SOCKS endpoint. The upstream Android artifact's ARM64 Linux ELF is not a substitute for these host executables.

The upstream project is MIT-licensed. The release ZIPs do not contain its license, so the stager includes the pinned license beside each executable. The Go release does not provide a third-party SBOM or bundled dependency notices; review dependency notices before redistributing the combined desktop application.

Stage both targets with `python3 desktop/scripts/native/masterdns/stage.py`, or select one with `--target linux-x86_64` or `--target windows-x86_64`. The script requires Python 3 and network access to GitHub.

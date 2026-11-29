# Opera Proxy desktop runtime

The desktop runtime uses the upstream opera-proxy command-line binary in SOCKS mode. The pinned source is [Alexey71/opera-proxy v1.30.0](https://github.com/Alexey71/opera-proxy/tree/57205a4bf61b55991c35841198cc27ead5ef6962). The v1.30.0 tag points to that commit. Its Makefile defines static, CGO-free Linux amd64 and Windows amd64 build targets.

The Linux x86_64 and Windows x64 release assets, byte sizes, and SHA-256 digests are recorded in manifest.json. The digest values come from the upstream GitHub release metadata. The stager verifies the downloaded asset size and SHA-256 before publishing it.

The upstream project is MIT licensed. Its LICENSE at the pinned commit is preserved in engine-opera/LICENSE.upstream; the stager verifies that file against the pinned SHA-256 and includes it alongside each runtime binary.

Stage one platform with Python 3:

    python3 desktop/scripts/native/opera/stage.py --target linux-x86_64
    python3 desktop/scripts/native/opera/stage.py --target windows-x86_64

Staged resources are written under desktop/src/main/resources/native/opera/<target>/. The source build definitions are in the pinned upstream Makefile; the runtime stager downloads the hash-pinned upstream release assets rather than compiling them.

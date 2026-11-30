# URnetwork SDK desktop staging

The desktop packaging workflow builds the official URnetwork C ABI from the
immutable SDK revision and toolchain pins in `lock.json`. It stages one
x86_64 shared library for each supported package target, with the SDK MPL-2.0
license, target-filtered third-party notices, and a build manifest next to the
library.

The source-lock dependency commits are checked against the gitlinks in the
pinned `urnetwork/build` revision. Its `connect` gitlink predates the pinned
SDK CGo module and has no `go.mod`, while `cgo/go.mod` explicitly replaces
`../../connect`; `lock.json` therefore pins an immutable SDK-specific `connect`
revision that includes both `go.mod` and the `sctp` submodule. The manifest
records the source-lock gitlink, the selected override commit, and hashes of
both replacement module files. The older SDK submodule in the build-source lock
is deliberately not checked out or used. The SDK's own `cgo/go.mod` and
`cgo/go.sum` remain authoritative for the module graph; staging uses
`-mod=readonly` and records every module checksum from `go.sum` in the output
manifest. The Linux build uses the pinned Go and Zig releases. The Windows
build invokes the pinned official `urnetwork/windows/build-sdk.ps1` script with
the pinned Go and UCRT llvm-mingw releases.

The pinned `glog` and `quic-go` forks declare the canonical Go module paths
`github.com/urnetwork/glog/v2026` and `github.com/urnetwork/quic-go/v2026`.
The pinned SDK and `connect` source revisions still use their unsuffixed paths,
which would make Go load the same local checkout as two modules. Staging
rewrites those imports and the three locked `go.mod` files to the canonical
`/v2026` paths and the immutable `v2026.0.0` local replacement version. The
source lock validates the exact replacement directories; no dependency is
resolved from a floating version.

`stage.py` uses only the Python standard library, runs on the matching x64 CI
runner, verifies toolchain archive SHA-256 values before extraction, checks the
resulting binary format/architecture, and writes outputs atomically into the
desktop resource tree. Its own SHA-256 and the lock-file SHA-256 are included
in the build manifest.

This staging step packages the C ABI library only. It does not package or
implement the authenticated host tunnel service, device packet pump, route
lifecycle, or session readiness. The desktop engine remains unavailable until
those pieces are integrated.

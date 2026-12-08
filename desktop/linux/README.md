# Linux root helper structure

`ozero-net-helper` is currently both the source and the installed root-owned
payload. The Debian repack script installs that file at
`/usr/libexec/ozero/ozero-net-helper`, and the installed-package check compares
the installed bytes with the source. The Polkit policy names that fixed path;
the desktop broker also pins it. Helper tests load the same file directly with
`SourceFileLoader`. The helper coverage job runs the complete Python test suite
against this file, measures branch coverage, and enforces its 95% gate.

Keep the helper at that fixed path, as one root-owned executable payload, and
keep the existing locked Polkit action, IPC, CLI modes, environment defaults,
and package ownership/modes unchanged while reducing source-file size. Do not
turn a source split into runtime imports: that would add files to the privileged
trust boundary and change what the installer and installed-byte checks audit.

## First extraction candidate

The first candidate is the protocol input and plan-validation group: duplicate
JSON-key rejection, bounded JSON decoding and request framing, request dispatch,
and route/HEV/WARP/ByeDPI request validation. These functions form one boundary
from untrusted IPC bytes to validated request data and have focused assertions
in `desktop/tests/test_helper_protocol_and_identity.py`. This is a source
organization target only; it does not authorize changes to accepted schemas,
limits, error messages, defaults, route policy, or privileged operations.

Before extracting it, add a deterministic build-time assembly step that emits
the same single Python payload consumed by package creation, the installed
byte-for-byte check, and `SourceFileLoader` tests. The installed helper must not
import sibling modules or consult caller-controlled module paths. Keep assembly
inputs and output explicit, reject missing or extra inputs, and compare the
assembled payload against the installed file in package validation.

The extraction can proceed only when the following checks are part of that
same change:

1. Tests exercise the assembled payload and the extracted protocol source for
   valid, malformed, oversized, duplicate-key, and unsupported requests, with
   the existing protocol errors and defaults unchanged.
2. The helper coverage job includes every extracted production source file in
   its measured scope without exclusions, and remains at or above its existing
   95% threshold with branch measurement enabled.
3. Package checks prove the installed path, root ownership, mode `0755`, fixed
   Polkit path/action, and exact assembled bytes. CLI/runtime behavior and the
   current environment-clearing launchers remain unchanged.

Until assembly, source coverage, and package parity can be validated together,
keep the audited single-file helper intact and treat this module plan as
unimplemented.

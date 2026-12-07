# Desktop branch consolidation

The PC tree combines the published Desktop fixes, the parallel Linux work, the installed Linux diagnostics and the gfVPN forwarding changes. No Android app or Android engine changes are included. A separate Android-parity prototype remains in the merge ancestry at `c7faa617`; it is not shipped in this tree because its old Main.kt would reintroduce superseded UI. The onboarding implementation is independently recoverable from `19b1bdb2`.

This consolidation does not establish Mint acceptance, tunnel recovery, or release readiness.

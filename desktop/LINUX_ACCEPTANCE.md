# Linux Desktop acceptance

Use the installed Debian package on a dedicated Linux Mint test machine. Record the package SHA-256, source commit, desktop scaling, available address families, and resolver backend. Keep the clean-profile run separate from the migrated-profile run.

## Network and recovery

- With a managed VPN active, decline the handover and verify that VPN and internet access remain unchanged. Then accept a handover and verify that the same managed connection comes back after Ozero stops and after a failed Ozero start.
- With an unmanaged VPN active, verify that the interface is identified and the UI explains manual switching. No foreign process, route, or policy rule should be changed.
- Repeat after the other VPN is stopped. Empty custom-table lookups, no-ops, and jumps that cannot skip Ozero routes are not active tunnels. A remaining effective lookup in the main table is still a blocker even when the custom table is empty. On refusal, confirm that no foreign rule was removed and that a second attempt does not require an Ozero disconnect if no lease remains.
- With the resolver unavailable, check for the specific DNS diagnostic and a sanitized helper log with the failed stage, command, and timeout or exit status. Check that the Ozero interface and lease are gone after failure. After restoring resolver health, retry without restarting Ozero.
- For a working WARP profile, confirm a peer handshake **and** external DNS/HTTPS over the VPN. Verify IPv4 and IPv6 independently when the baseline and profile support them. Verify the egress using a VPN-specific signal as well as HTTPS, then disconnect and compare routes, policy rules and DNS to the baseline.
- Generate a WARP profile from an empty app configuration, then connect without touching the selected card or restarting the app. In the same clean-profile run, verify the built-in Sing-box subscription appears exactly once and that restarting preserves a user-edited subscription. Try ByeDPI before and after selecting a compatible Sing-box profile.

## Engine screens

At 460 dp, compare each engine with Android using **select → Parameters → Back → connect → cancel → failure → retry**. Check the home and Settings entry points separately. The former returns to Home, the latter returns to the previous scroll position in Settings. Reach the final engine both by wheel and by dragging the horizontal scrollbar. While a home connection is pending, the power control must cancel it without a second cancel button.

| Selection | Parameters destination | Linux-specific expectation |
| --- | --- | --- |
| Auto | Auto mode | Cancel stops the attempt and any fallback. |
| ByeDPI | ByeDPI | Linux starts the policy-TUN chain only with a selected Sing-box profile. Failures carry the ByeDPI tag when selected manually. |
| WARP | WARP | Registration, saved-profile selection, handshake, egress, and rollback are separate checks. |
| WARP 2 | MASQUE | Test with a registered MASQUE profile, not a WireGuard profile. |
| Sing-box | Sing-box | Test both a subscription node and an imported profile. |
| FPTN | FPTN | Select a server from a valid token before testing traffic. |
| MasterDNS | MasterDNS | Use its own validated resolver and runtime configuration. |
| Opera Proxy | Opera Proxy | Select and pin the server before connecting. |
| URnetwork | URnetwork | First-time consent and account state are separate from transport readiness. |
| Telegram WSS | Telegram WSS | If the runtime is unavailable, verify the platform-specific explanation. |
| gfVPN | gfVPN | Visible but unavailable on Desktop. Do not count as a successful connection. |

Compilation, screen titles, and mocked helper tests are not evidence of traffic through an installed VPN.

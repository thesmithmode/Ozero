# Linux Desktop acceptance

Use the installed Debian package on a dedicated Linux Mint test machine. Record the package SHA-256, source commit, desktop scaling, available address families, and resolver backend. Keep the clean-profile run separate from the migrated-profile run.

## Automated installed-package traffic evidence

The `linux-deb` CI job installs the Debian package, then runs its installed launcher as the unprivileged user inside a newly created network namespace containing only loopback. The smoke uses the normal Sing-box connection path and installed network helper to create the HEV tunnel. It checks that reserved IPv4 and IPv6 test destinations route through the tunnel, sends HTTP marker requests through both families and a DNS query through IPv4, and verifies that a controlled local SOCKS endpoint receives the expected destinations and returns the expected responses. It repeats connect, traffic, and disconnect twice, then checks that routes, rules, interfaces, direct loopback access, and the helper process return to their initial state.

This verifies the installed package's Linux IPv4 and IPv6 tunnel data paths and reconnect/cleanup against isolated test endpoints. The SOCKS endpoint is a local test fixture; the reserved destinations are not Internet hosts. This smoke does not verify public DNS/HTTPS, public egress IP, a live WARP or Sing-box server, IPv6 public egress, or behavior on a Linux Mint or other live Ubuntu desktop. Keep those live acceptance checks below open. A READY state or successful peer handshake alone is not evidence of external traffic.

## Replay a built Debian package

Choose a trusted Desktop packages run with a non-expired `ozero-linux-deb` artifact. Use the run ID from the Actions URL, not the package artifact ID. Run the prebuilt-package workflow on `PC` via a replay tag:

```bash
git fetch origin PC
git push origin "FETCH_HEAD:refs/tags/deb-replay/<run-id>"
```

To replay the same artifact again, add a new suffix such as `deb-replay/<run-id>-retry2`. This is a replay tag, not a release tag.

To build a new Debian candidate without waiting for Windows, point a `deb-build/<label>` tag at the desired `PC` commit. Once the Linux package job succeeds, replay its artifact using that build's run ID. The normal Desktop CI on `PC` still runs separately.

For a Kotlin-only change, `deb-build/reuse-<source-run-id>-<label>` can use the native artifacts of an earlier successful Linux package job on `PC`. The reuse gate requires the full artifact set and unchanged native inputs and job definitions. If it refuses reuse, run an ordinary `deb-build/<label>` build.

The replay installs the selected artifact without rebuilding it. Use the Actions job summary and its diagnostic artifact to review every attempted scenario. The runner is Ubuntu 22.04, the base used by Linux Mint 21, with controlled network fixtures. It does not replace acceptance on a Mint machine with the real Karing application and live Internet traffic.

An unrecognized tunnel must be reported without changing its routes or killing its process. The replay removes its own fixture before attempting clean traffic checks. This cleanup is test harness behavior, not an Ozero handover. A separate scenario exercises consented handover and restoration in the installed helper against a simulated NetworkManager connection with real TUN networking.

The replay verifies the installed app's typed refusal for effective IPv4 and IPv6 rules, and actual tunnel traffic when only empty-table lookups and inert `nop` rules remain. The managed fixture checks decline, injected DNS failure with rollback, immediate retry, and restoration when Ozero disconnects. Every scenario has its own result, even if an earlier scenario fails.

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

The PC Linux engine contract check reports each of the ten engine IDs separately. The eight available engines are checked with local adapter and lifecycle tests. For Telegram WSS and gfVPN, the check verifies the unavailable state and does not report successful traffic. The independent installed Debian replay and native Linux traffic smokes provide the packet-level evidence described above. Live-service acceptance is separate from all three.

## Regression evidence and remaining limits

| Reported behavior | Code and regression coverage | Diagnostic evidence or remaining check |
| --- | --- | --- |
| Active VPN prevented WARP startup | WARP retains the structured conflict and retries with explicit handover consent. Helper tests cover managed handover and refusal without changing an unmanaged tunnel. | Helper records the failing operation and sanitized stack. Unsupported VPNs still need to be switched off in their own app. Verify handover and restoration on Mint. |
| Early rules remained after the VPN stopped | Helper tests distinguish empty custom-table lookups, bounded jumps and no-ops from an effective early lookup in `main`. No automatic foreign rule deletion. | Refusal records the address family and priority. An effective foreign rule still blocks startup until it is removed by its owner or administrator. |
| Resolver failed on clean routes | Inspection and DNS updates use bounded commands and typed failures. Tests cover activation timeout, legacy status fallback, and permission errors without leaking stderr or DNS addresses. | Confirm systemd-resolved owns its bus name on Mint. A resolver outage is still a safe refusal, not successful WARP egress. |
| Retry required an extra disconnect | WARP startup and policy-target tests cover a clean failure, immediate retry, and cleanup completion before the caller proceeds. | Failed cleanup retains a lease for an explicit retry and emits diagnostics. Confirm routes and DNS return to baseline on installed-package failures. |
| Generated WARP profile appeared selected but did not start | The profile card and startup use the same selection resolver. Store regression covers the first saved profile and persisted selection. | Registration and persistence failures have distinct sanitized logs. Real registration followed by immediate connect remains a Mint acceptance step. |
| Clean ByeDPI lacked Sing-box and logged as Auto | The settings regression checks the dependency link and disabled start. The engine-label regression covers manual ByeDPI. | A Linux start rejected for a missing profile logs under ByeDPI, including starts from the settings flow. |
| Parameters led to the wrong engine | Navigation tests cover every engine mapping and exercise the real root's Auto and WARP entry points. | Full per-engine start, cancel and retry with working credentials still requires the installed package. |
| Back lost the caller or settings position | Root UI regression covers Home → Parameters → Home and Settings → detail → same scroll position. | Navigation and scrolling do not need routine log entries. |
| Built-in subscription was missing | Store regression checks the packaged preset, no duplicates, and preservation of user edits. Failure during seeding keeps already loaded subscriptions. | Read and seed failures are logged separately with sanitized causes. Network availability of the subscription is a separate check. |
| Engine row clipped and cancel was duplicated | Home regressions exercise scrolling by wheel and thumb at 460 dp, and cancellation via the primary power button. | Start, cancel and cleanup outcomes are diagnosed by engine and helper lifecycle, not by logging UI gestures. |

## Upstream behavior behind the remaining cases

- sing-tun adds both lookups in its custom table and a separate `not dport 53 lookup main suppress_prefixlength 0` rule. The latter is not made inert by an empty custom table. Ozero accepts the suppressed main lookup when the observed main table has only ordinary default routes. A specific route can still preempt a full tunnel, so the helper refuses that case without deleting or overriding foreign policy. [sing-tun rule construction](https://github.com/SagerNet/sing-tun/blob/dev/tun_linux.go) · [ip-rule manual](https://man7.org/linux/man-pages/man8/ip-rule.8.html)
- On systemd versions using the D-Bus path, the resolve1 activation entry delegates to the systemd service. A persistent activation failure is not evidence that there are no DNS routes. The helper retries a transient activation timeout once and rejects empty or malformed legacy status instead of treating it as clean. It does not restart the host resolver or change its service configuration. [resolve1 activation entry](https://github.com/systemd/systemd/blob/main/src/resolve/org.freedesktop.resolve1.service) · [systemd-resolved manual](https://www.freedesktop.org/software/systemd/man/latest/systemd-resolved.service.html)

Karing's GUI points to its sing-box fork. At the inspected fork revision the TUN inbound passes its table and rule indices to sing-tun v0.8.0-beta.18. That version cleans the configured rule range at startup and shutdown, and returns at the first deletion error. It does not show a scheme for taking ownership of other clients' rules. Ozero keeps its own lease journal and does not copy range deletion for a foreign VPN. Its RPDB check now scans past an earlier ambiguous rule in the same family to identify an active VPN rule. If no active owner is found and an earlier lookup can still bypass Ozero, it remains a refusal. [Karing's pinned core dependencies](https://github.com/KaringX/sing-box/blob/73603b201141ee9bab41af76995808ccfc45209f/go.mod) · [sing-tun cleanup](https://github.com/SagerNet/sing-tun/blob/v0.8.0-beta.18/tun_linux.go#L998-L1030)

The same sing-tun version invokes `resolvectl` in a background goroutine and discards command errors. It can therefore finish TUN startup without proof that the OS accepted the DNS configuration. This is not a recovery path for an unavailable resolver and does not meet Ozero's DNS acceptance condition. [Pinned sing-tun DNS setup](https://github.com/SagerNet/sing-tun/blob/v0.8.0-beta.18/tun_linux.go#L1071-L1096)

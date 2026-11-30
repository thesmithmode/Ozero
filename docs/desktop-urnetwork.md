# URnetwork on desktop

The desktop URnetwork model currently stores non-secret preferences and validates an in-memory session payload. It does not connect. `UrnetworkDesktopAvailability` must stay unavailable until a desktop host runtime proves the full session lifecycle.

## Why the SDK library is not enough

The upstream C ABI is a binding to the URnetwork SDK. Its device API includes packet callbacks and packet send operations, so the library can participate in a packet path. A verified `.so` or `.dll` still proves only that the SDK library was built for a target; it does not provide the host tunnel service around it. The host integration still has to:

- obtain an authenticated client JWT and the runtime network-space bootstrap values without asking users to invent them;
- create and own an authenticated device session, including refresh and secret cleanup;
- create the OS tunnel interface and pump packets between that interface and the SDK;
- keep SDK control-plane sockets outside the tunnel and fail closed when socket routing protection cannot be applied;
- report readiness only after the SDK session and packet path are live;
- stop the SDK loops, close the tunnel, remove routes and DNS changes, and release all handles on error, cancellation, and normal shutdown.

Android's corresponding SDK session and TUN lifecycle are implemented by `UrnetworkRuntime`, `RealUrnetworkSdkBridge`, and `OzeroVpnService`; Android's `IoLoop` accepts the VPN service's TUN descriptor. The C ABI exposes SDK packet operations, but does not create an equivalent Linux or Windows tunnel device, configure routes, or manage those operating-system resources by itself. Desktop still needs a host adapter that owns the SDK device/session and joins packet callbacks to the OS tunnel with protected control-plane routing and rollback.

## Availability contract

`UrnetworkDesktopSessionConfig.validate` checks payload shape only. A `Validation.Ready` value is not permission to start, and the payload must remain in memory. `UrnetworkDesktopAvailability.diagnose` must continue to return unavailable for valid config until a host adapter exists and lifecycle tests cover Linux and Windows independently. Diagnostics may include field names and missing capability names, never the JWT or bootstrap JSON.

The desktop engine must not be registered as connectable, selected by automatic routing, or marked ready solely because a staged SDK library exists. Enablement requires a reviewable end-to-end adapter contract and tests for bootstrap, authenticated session establishment, socket protection, packet flow, route and DNS setup, readiness, cancellation, unexpected loop exit, cleanup, and restart.

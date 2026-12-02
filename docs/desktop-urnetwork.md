# URnetwork on desktop

Desktop URnetwork uses the pinned SDK C ABI on Linux and Windows x86_64. The host adapter performs the Android wallet-auth/bootstrap sequence, creates the local SDK device, and pumps SDK packet batches to an OS packet tunnel. Client JWTs, network-space JSON, and the wallet private key remain in process/private app storage and are not exported in backups or logs.

## User consent and authentication

The first connection opens a visible terms dialog. Acceptance is stored as a non-secret preference and included in encrypted preference backups. The SDK network-create call passes `terms=true` only after this explicit acceptance. The keypair is Ed25519; wallet authentication signs `ozero-auth-v1:<base58-public-key>` and sends the padded Base64 signature expected by Android.

## Tunnel lifecycle

Windows opens the packaged Wintun runtime, activates the full-tunnel route and egress guard, and keeps SDK control-plane endpoints on the physical uplink. Linux asks `ozero-net-helper` to create an owner-bound persistent TUN, configure its addresses and MTU, and establish the protected route lease before opening the packet device. The route lease is removed before the TUN lease. Startup failure, disconnect, unexpected SDK exit, and application exit all flow through the session cleanup path; incomplete cleanup leaves the connection failed and blocks another engine start.

The host adapter also exposes an egress-only target for the shared sing-box Bridge classifier. Preparing this target creates and validates the URnetwork interface, addresses, MTU, and resolved control-plane host routes without claiming the system default route. The classifier owns the single route/WFP lease and must include the target's exact `bypassRoutes` before starting the SDK session. The target reports ready only after the SDK is authenticated and its bidirectional packet bridge is alive; its exit signal and close path cover SDK, packet bridge, interface, and private runtime cleanup. Close the classifier lease before closing this target so no route points to a removed interface. Full-tunnel mode continues to own its existing route lease.

The Linux helper uses its existing journaled route lease to roll back route rules. Its persistent TUN lease belongs to the calling UID and rejects setup while another Ozero tunnel is active. The SDK packet-batch framing follows the pinned ABI's unsigned 16-bit big-endian packet lengths.

## Limits

The staged SDK and Wintun assets target x86_64. Linux connection requires the packaged `ozero-net-helper` with pkexec authorization and kernel TUN support. A successful CI build does not verify account creation against the live service, network-provider behavior, or privileged route changes on every distribution; the desktop integration includes a local bidirectional packet bridge smoke test and deterministic framing tests.

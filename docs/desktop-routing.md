# Desktop traffic routing

Desktop currently installs system route plans for full-tunnel sessions. The route plans include the selected tunnel routes and the endpoint bypass routes needed to keep the tunnel transport reachable. They do not select traffic by application, and they do not implement local-network bypass rules.

The desktop “Разделение трафика” screen lists the Android routing modes so users can see which behavior is available. “Все приложения” describes the current system-wide tunnel behavior. LAN bypass, allowlist, and blocklist remain unavailable; the UI does not persist or apply pretend selections.

Per-app routing requires a process-scoped routing contract for both Windows and Linux and integration in each desktop tunnel backend. A future implementation must define how process identity is represented, how rules are applied and removed across reconnects, and how unsupported backends report capability. LAN bypass separately requires explicit platform route policy and lifecycle cleanup. Until those contracts exist, desktop exposes neither setting as an active control.

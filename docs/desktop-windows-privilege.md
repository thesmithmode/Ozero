# Windows desktop privilege boundary

Ozero's Windows UI starts only with an unelevated token. An elevated token, or a token status that cannot be queried, stops startup before Compose and any engine or native child process is created. This prevents bundled engines staged under `%TEMP%` from inheriting administrator rights.

Windows tunnel setup still performs WFP, route, DNS, Wintun, and WARP service operations in the desktop process. Those operations require administrator rights and are unavailable from the unelevated UI. A release-ready Windows VPN requires a separately installed privileged service with a narrow, typed local IPC contract, protected runtime installation, and service-owned recovery and uninstall cleanup. Until that exists, users must not run the desktop UI as administrator.

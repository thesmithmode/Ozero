# Desktop integration

Desktop VPN runtime lives in the `desktop` module. Keep Android runtime effects out of shared code. Desktop UI follows Android behavior where platform constraints permit.

## Linux

The installed root helper exposes the narrow Polkit action `org.ozero.vpn.session`. Restrict execution to the fixed helper path and `session` argument, with validated IPC operations. Authorization belongs to the current application broker session. Connection failures and cancellations must restore routes and DNS and log sanitized diagnostics.

The unprivileged `ozero-auth-agent` registers a one-use Polkit listener for its own process and launches the fixed `pkexec` command as its direct child. It accepts only the session action and helper path. Polkit handles authentication through its session API. Credentials never pass through the JVM or broker protocol. GTK, registration, security and launch failures stop the request and produce a safe diagnostic in Ozero. The installed agent does not fall back to another authentication window. A failed authentication can be retried in the same Ozero dialog up to three submissions. Cancellation ends the request immediately.

The dialog is associated with the JVM window on X11 when the window manager exposes its PID. Wayland does not support this cross-process association, so the dialog is a separate window. When Polkit selects another account, the dialog displays that account. Password entries are hidden and cleared on submission or cancellation. Linux Debian packaging builds the agent on the CI runner using GTK 3, X11 and libpolkit-agent-1 development packages. The installed agent is root-owned and runs without elevation. A missing graphical display produces an explicit Ozero authorization error.

Installed-package tests must cover traffic, reconnect, cleanup, IPv4/IPv6, DNS and kill-switch behavior. A ready state alone does not establish traffic delivery. See [Linux acceptance](../desktop/LINUX_ACCEPTANCE.md) and [helper documentation](../desktop/linux/README.md).

## Windows

The UI runs without elevation. A separate service owns privileged operations through validated IPC. Do not execute elevated native runtimes from user-writable directories. Verify service recovery and cleanup during update and uninstall. See [privilege boundaries](desktop-windows-privilege.md).

## Verification

Desktop workflows cover native runtime, network routing, package installation, Kotlin tests, lint and coverage. Kotlin coverage verification requires 95% of lines and branches. Reusable workflows require a desktop reference and package version, and use final coverage mode. Installed package checks and isolated traffic checks provide distinct evidence.

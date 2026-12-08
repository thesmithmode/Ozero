# Desktop platform and package support

This page describes the desktop package targets and the platform evidence available in the `PC` branch. A CI build or isolated smoke is not a claim of release readiness or of successful public VPN egress.

## Targets and evidence

| Platform | Package target | Build and verification evidence | Support boundary |
| --- | --- | --- | --- |
| Linux | x86_64 (`amd64`), Debian `.deb` | The package workflow builds and installs the DEB on Ubuntu 22.04, then runs installed-package checks in an isolated network namespace. | The package format is for Debian/Ubuntu-family systems. Ubuntu 22.04 is the current automated baseline; no broader distro/version matrix is claimed. Linux Mint installation and live desktop acceptance remain unverified. |
| Windows | x64, `.exe` installer | The package workflow runs on `windows-2022` and exercises installed-package/service checks. | The produced target is 64-bit Windows. `windows-2022` identifies the CI runner, not a declared minimum Windows client version; no Windows release compatibility matrix is claimed. |

The Gradle desktop metadata produces only `Deb` and `Exe` installer formats. This branch does not produce RPM, AppImage, Flatpak, macOS, or ARM64 desktop packages. Availability of a Debian-family package does not establish compatibility with every derivative or release. Likewise, CI platform checks do not replace installation and network acceptance on each intended desktop OS.

For Linux acceptance scope and the limits of the isolated traffic checks, see [Linux Desktop acceptance](LINUX_ACCEPTANCE.md).

## Versions and updates

The About screen opens the official [GitHub Releases page](https://github.com/thesmithmode/Ozero/releases) only after the user clicks it. Desktop package versions default to `0.1.<GITHUB_RUN_NUMBER>` in CI and `0.1.0` outside CI unless overridden. The desktop app does not check for updates or install them automatically. Check manually whether a release includes a desktop installer; as of 2026-12-08, the latest public release (`v1.1.4`) contains APK files only. Older release tags include desktop packages.

## Политика платформ и пакетов для ПК

Эта страница описывает цели desktop-пакетов и имеющиеся проверки в ветке `PC`. Сборка или изолированный smoke в CI не подтверждают готовность к выпуску или прохождение публичного VPN-трафика.

| Платформа | Цель пакета | Сборка и подтверждающие проверки | Границы подтверждённой поддержки |
| --- | --- | --- | --- |
| Linux | x86_64 (`amd64`), Debian `.deb` | Workflow собирает и устанавливает DEB на Ubuntu 22.04, затем проверяет установленный пакет в изолированном сетевом пространстве имён. | Формат пакета предназначен для систем семейства Debian/Ubuntu. Ubuntu 22.04 — текущая автоматизированная базовая среда; более широкая матрица дистрибутивов и версий не заявлена. Установка и приёмка на Linux Mint и реальном рабочем столе ещё не подтверждены. |
| Windows | x64, установщик `.exe` | Workflow пакетов запускается на `windows-2022` и проверяет установленный пакет и жизненный цикл службы. | Цель сборки — 64-разрядная Windows. `windows-2022` обозначает CI runner, а не минимальную версию клиентской Windows; матрица совместимости версий Windows не заявлена. |

Метаданные Gradle для desktop собирают только установщики форматов `Deb` и `Exe`. Ветка не выпускает пакеты RPM, AppImage, Flatpak, macOS или ARM64. Наличие Debian-пакета само по себе не подтверждает совместимость со всеми производными дистрибутивами и их версиями. Проверки CI также не заменяют установку и сетевую приёмку на каждой целевой настольной ОС.

Объём приёмки Linux и ограничения изолированных проверок трафика описаны в документе [приёмки Linux Desktop](LINUX_ACCEPTANCE.md).

## Версии и обновления

Экран «О приложении» открывает официальную [страницу GitHub Releases](https://github.com/thesmithmode/Ozero/releases) только после нажатия пользователем. Версия desktop-пакета в CI по умолчанию имеет формат `0.1.<GITHUB_RUN_NUMBER>`, вне CI — `0.1.0`, если значение не переопределено. Приложение не проверяет наличие обновлений и не устанавливает их автоматически. Проверяйте вручную, содержит ли релиз установщик для ПК: по состоянию на 08.12.2026 последний публичный релиз (`v1.1.4`) содержит только APK-файлы. В более старых релизах есть desktop-пакеты.

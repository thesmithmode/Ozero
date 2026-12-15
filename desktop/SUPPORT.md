# Desktop platform and package support

This page describes the desktop package targets and the platform evidence available in the `PC` branch. A CI build or isolated smoke is not a claim of release readiness or of successful public VPN egress.

## Targets and evidence

| Platform | Package target | Build and verification evidence | Support boundary |
| --- | --- | --- | --- |
| Linux | x86_64 (`amd64`), Debian `.deb` | The package workflow builds and installs the DEB on Ubuntu 22.04. After that job succeeds, a distro smoke matrix runs on Ubuntu 22.04, Ubuntu 24.04, and Debian 12 (the Debian 12 container runs on an Ubuntu 24.04 runner). Check the exact CI run for results. | The package format targets Debian/Ubuntu-family systems. Automated smoke coverage is defined for Ubuntu 22.04, Ubuntu 24.04, and Debian 12; each matrix result depends on the primary package job and must be confirmed in CI. Linux Mint installation and live desktop acceptance remain unverified. |
| Windows | x64, `.exe` installer | The package workflow runs on `windows-2022` and exercises installed-package/service checks. | The produced target is 64-bit Windows. `windows-2022` identifies the CI runner, not a declared minimum Windows client version; no Windows release compatibility matrix is claimed. |

The Gradle desktop metadata produces only `Deb` and `Exe` installer formats. This branch does not produce RPM, AppImage, Flatpak, macOS, or ARM64 desktop packages. Availability of a Debian-family package does not establish compatibility with every derivative or release. Likewise, CI platform checks do not replace installation and network acceptance on each intended desktop OS.

For Linux acceptance scope and the limits of the isolated traffic checks, see [Linux Desktop acceptance](LINUX_ACCEPTANCE.md).

## Versions and updates

The About screen opens the official [GitHub Releases page](https://github.com/thesmithmode/Ozero/releases) only after the user clicks it. Desktop package versions come from `desktop-vX.Y.Z` git tags (`desktop/scripts/package/desktop-version.py`): a tagged commit builds `X.Y.Z`, later commits build `X.Y.(Z+1)~dev.N` for the .deb, and without a desktop tag the preview is `0.1.<GITHUB_RUN_NUMBER or 0>~dev`. An explicit release version still overrides this. See `desktop/linux/UPDATES.md` for the planned update channel. The desktop app does not check for updates or install them automatically. Check manually whether a release includes a desktop installer; as of 2026-12-08, the latest public release (`v1.1.4`) contains APK files only. Older release tags include desktop packages.

## Interface language

The desktop UI has a language selector and applies the saved language preference through `DesktopStrings`. It offers the system default and the language choices shared with Android. Most translated UI strings come from Android string resources; the desktop `ResourceBundle` (`desktop-ui_ru.properties`) supplies a small set of Linux prerequisite messages. The presence of the selector does not by itself establish complete translation coverage for every screen or language. Review the current UI resources and screens when assessing translation completeness.

## Язык интерфейса

В desktop есть выбор языка, а сохранённое предпочтение применяется через `DesktopStrings`. Доступны системный язык и варианты, общие с Android. Большинство строк интерфейса берётся из ресурсов Android; desktop `ResourceBundle` (`desktop-ui_ru.properties`) содержит несколько сообщений о требованиях для Linux. Само наличие выбора языка не подтверждает полноту перевода всех экранов и вариантов. Полноту следует оценивать по актуальным ресурсам и экранам.

## Sing-box settings

Desktop supports importing a profile, selecting a subscription profile, composing a chain, sorting servers by name, and refreshing user-added subscriptions. Subscription update timestamps use local time, and failed updates retain cached profiles while showing the failed attempt.

Desktop does not offer latency probing or automatic fastest-server selection. Android's probe depends on the bound `SingboxProbeEngineService`, which starts a temporary sing-box runtime and routes HTTP 204 probes through each candidate profile. The desktop implementation exposes no equivalent isolated probe API: `SingboxDesktopConnection` starts the actual policy TUN and changes routes. Reusing that connection for per-server tests would alter system routing while settings are open, so the Android probe is not presented as a desktop setting.

Android's advanced DNS and probe-timeout controls are tied to that probe runtime. Desktop has no per-profile probe timeout or probe DNS setting; its system DNS selection is in General settings. Desktop provides a control to restore missing built-in subscription presets (`DesktopSingboxPresets.missing`); it adds only missing entries after user confirmation. It does not automatically open third-party sources without an explicit user choice.

## Политика платформ и пакетов для ПК

Эта страница описывает цели desktop-пакетов и имеющиеся проверки в ветке `PC`. Сборка или изолированный smoke в CI не подтверждают готовность к выпуску или прохождение публичного VPN-трафика.

| Платформа | Цель пакета | Сборка и подтверждающие проверки | Границы подтверждённой поддержки |
| --- | --- | --- | --- |
| Linux | x86_64 (`amd64`), Debian `.deb` | Workflow собирает и устанавливает DEB на Ubuntu 22.04. После успеха этой job запускается матрица проверки дистрибутивов: Ubuntu 22.04, Ubuntu 24.04 и Debian 12 (контейнер Debian работает на runner Ubuntu 24.04). Результат нужно сверять с конкретным запуском CI. | Формат пакета предназначен для систем семейства Debian/Ubuntu. Автоматизированная smoke-матрица определена для Ubuntu 22.04, Ubuntu 24.04 и Debian 12; результат каждого пункта зависит от успешной основной сборки пакета и подтверждается по CI. Установка и приёмка на Linux Mint и реальном рабочем столе ещё не подтверждены. |
| Windows | x64, установщик `.exe` | Workflow пакетов запускается на `windows-2022` и проверяет установленный пакет и жизненный цикл службы. | Цель сборки — 64-разрядная Windows. `windows-2022` обозначает CI runner, а не минимальную версию клиентской Windows; матрица совместимости версий Windows не заявлена. |

Метаданные Gradle для desktop собирают только установщики форматов `Deb` и `Exe`. Ветка не выпускает пакеты RPM, AppImage, Flatpak, macOS или ARM64. Наличие Debian-пакета само по себе не подтверждает совместимость со всеми производными дистрибутивами и их версиями. Проверки CI также не заменяют установку и сетевую приёмку на каждой целевой настольной ОС.

Объём приёмки Linux и ограничения изолированных проверок трафика описаны в документе [приёмки Linux Desktop](LINUX_ACCEPTANCE.md).

## Версии и обновления

Экран «О приложении» открывает официальную [страницу GitHub Releases](https://github.com/thesmithmode/Ozero/releases) только после нажатия пользователем. Версия desktop-пакета берётся из git-тегов `desktop-vX.Y.Z`: коммит с тегом собирается как `X.Y.Z`, следующие коммиты — как `X.Y.(Z+1)~dev.N` для .deb, а без desktop-тега — `0.1.<номер прогона CI или 0>~dev`. Явно заданная версия релиза имеет приоритет. План канала обновлений — в `desktop/linux/UPDATES.md`. Приложение не проверяет наличие обновлений и не устанавливает их автоматически. Проверяйте вручную, содержит ли релиз установщик для ПК: по состоянию на 08.12.2026 последний публичный релиз (`v1.1.4`) содержит только APK-файлы. В более старых релизах есть desktop-пакеты.

## Язык интерфейса

В desktop-версии пока нет выбора языка. Видимые надписи в основном заданы на русском и хранятся непосредственно в Compose-экранах. Единственный `ResourceBundle` desktop — `desktop-ui_ru.properties` — содержит три сообщения о требованиях для Linux и не является полным переводом интерфейса. Второго полного набора ресурсов desktop нет, поэтому приложение не может честно предложить выбор между двумя переведёнными языками.

Настройки desktop и архивы резервных копий сохраняют поле `languageTag`, но интерфейс desktop не использует его для выбора локали. Сохранённый тег не влияет на отображаемый язык. Ранее пункт в настройках лишь открывал русскоязычное уведомление и не менял язык. Возвращать выбор следует после того, как весь текст интерфейса будет покрыт полными ресурсами для каждого предлагаемого языка, а выбранная локаль будет применяться при запуске и после изменения.

## Настройки sing-box

Desktop поддерживает импорт профиля, выбор профиля подписки, сборку цепочки, сортировку серверов по имени и обновление подписок, добавленных пользователем. Время обновления показано в локальном часовом поясе; при ошибке остаются сохранённые серверы и отображается результат последней попытки.

В desktop нет проверки задержки и автоматического выбора самого быстрого сервера. Android-проверка зависит от связанного сервиса `SingboxProbeEngineService`: он запускает временный sing-box runtime и проводит HTTP 204-проверки через каждый профиль-кандидат. В desktop нет эквивалентного изолированного API: `SingboxDesktopConnection` поднимает настоящий policy-TUN и меняет системные маршруты. Повторное использование этого подключения для проверки серверов изменяло бы маршрутизацию, пока открыт экран настроек, поэтому Android-проверка не включена в desktop.

Расширенные DNS-настройки и время ожидания Android относятся к этому probe runtime. В desktop нет DNS или тайм-аута отдельной проверки профиля; системный DNS выбирается в общих настройках. В desktop есть действие восстановления отсутствующих встроенных подписок (`DesktopSingboxPresets.missing`); оно добавляет только отсутствующие записи после подтверждения пользователя. Сторонние источники автоматически не открываются без явного выбора пользователя.

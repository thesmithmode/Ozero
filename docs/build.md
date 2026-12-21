# Сборка и выпуск APK

## Ветки и готовые артефакты

Разработка ведётся в `dev`, а default branch GitHub — `main`. Рабочую ветку создавайте от `dev` и направляйте изменения туда. Push в `main` или тега `v*.*.*` запускает [release.yml](../.github/workflows/release.yml), поэтому `main` не используется для проверки документации или пробной сборки.

[CI](../.github/workflows/ci.yml) запускается при push в `dev`, PR в `main`, `dev` и `PC`, вручную и через вызов workflow. При наличии PR для того же SHA push может пропустить дублирующие проверки. При доступной квоте Debug APK сохраняется как artifact `debug-apk`. Готовые release APK находятся в [Releases](https://github.com/thesmithmode/Ozero/releases).

## Desktop preview (экспериментальная сборка)

Ветка `PC` содержит предварительную оболочку Compose Desktop. [Desktop workflow](../.github/workflows/desktop.yml) запускается при push в `PC` и `PC-grok-bot`, PR в `PC`, вручную и через вызов workflow. Тег `deb-build/*` запускает сборку пакета. В push-прогонах `PC` и `PC-grok-bot` Android CI и проверки нативного покрытия вызываются из Desktop workflow. Linux-контракты используют JUnit XML уже выполненных тестов, Windows-шарды используют общий кэш компиляции тестов. Общее покрытие собирается из результатов платформ без повторного запуска тестов. При получении данных проверяются идентификаторы прогона и SHA. Workflow загружает Windows x64 `.exe` и Linux x64 `.deb` как артефакты `ozero-windows-exe` и `ozero-linux-deb`. Linux-пакет рассчитан на Debian/Ubuntu. RPM, AppImage и Flatpak пока не поддерживаются.

Перед упаковкой workflow подготавливает проверенные native-runtime assets. Локальная упаковка требует те же файлы в `desktop/src/main/resources/native`. Команды упаковки по текущему workflow:

Windows UI блокирует elevated token до запуска Compose и bundled engines. Привилегированные WFP, routes, DNS, WARP и HEV tunnel lifecycle выполняет установленный LocalSystem network broker через аутентифицированный named pipe с ограниченным типизированным протоколом; UI остаётся непривилегированным и не запускает WARP/HEV runtime напрямую. Установленный Windows package smoke проверяет broker start/stop WARP и HEV из unelevated UI. Проверки Windows CI/SCM, Job Object crash cleanup и native tunnel/route cleanup ещё требуют подтверждения; детали и границы проверки — в [Windows privilege boundary](desktop-windows-privilege.md).

```bash
./gradlew -p desktop packageDistributionForCurrentOS
```

```powershell
.\gradlew.bat -p desktop packageDistributionForCurrentOS
```

Workflow выполняет сетевые smoke-проверки sing-box, ByeDPI и HEV через реальные Linux/Windows tunnel interfaces; Linux job также проверяет установленный `.deb` и запущенный GUI. Эти проверки покрывают только заданные CI-топологии и не подтверждают работу каждого движка с любым провайдером или наличие защищённого Windows service boundary.

gfVPN остаётся release blocker для desktop: встроенный `classes.dex` требует Android runtime, а `libgojni.so` собран только для Android ARM64. Desktop TUN уже предоставляет packet-device контракт, но Android-сервис и `ParcelFileDescriptor` не могут управлять им. HEV принимает необязательные SOCKS credentials от proxy session; Linux helper и Windows broker передают их только в закрытый конфиг текущей сессии и удаляют его при cleanup. Поддерживаемого upstream runtime/API для Windows x64 и Linux x64 по-прежнему нет. Для интеграции нужны разрешённые platform runtimes и документированный desktop контракт `start/stop/probe`, network/DNS/CAPTCHA callbacks, конфигурация и права на сборку и распространение этих вариантов. Также нужно подтвердить mapdns и обход физического underlay для соединений самого SDK. Пока этого нет, gfVPN не подключается на ПК; экран каталога явно предупреждает, что сохранение выбора не запускает VPN.

## Окружение

- JDK 17.
- Android SDK: `compileSdk = 35`, `targetSdk = 35`, `minSdk = 24`.
- Gradle Wrapper из репозитория. Текущие Gradle/AGP/Kotlin закреплены в [wrapper properties](../gradle/wrapper/gradle-wrapper.properties) и [version catalog](../gradle/libs.versions.toml).
- Для подготовки артефактов: Git, GitHub CLI, Python 3, `unzip`, `zip`, `jar`; доступ к GitHub Releases и Maven/Google repositories.
- Для HEV в release workflow используется NDK r27c. Собственная сборка FPTN использует отдельное окружение из [Dockerfile.fptn](../build-tools/Dockerfile.fptn).

Production APK рассчитан на `arm64-v8a`. Свойство `ozero.soak.x86_64` служит Android soak; оно не означает поддержку всех движков на x86_64.

```bash
git clone --branch dev https://github.com/thesmithmode/Ozero.git
cd Ozero
```

Задайте путь Android SDK через `ANDROID_HOME` или локальный `local.properties`. Не коммитьте локальные пути, keystore, пароли или private keys.

## Подготовка зависимостей

Не все SDK и `.so` скачиваются при обычном запуске Gradle. Для сборки из чистого clone воспроизведите этапы подготовки из `assembleDebug` в [ci.yml](../.github/workflows/ci.yml), а для полноценного release — из `build-apk` в [release.yml](../.github/workflows/release.yml).

| Компонент | Фактическая подготовка |
|-----------|-----------------------|
| ByeDPI и MasterDNS | Gradle-задачи `:engine-byedpi:downloadBinaries` и `:engine-masterdns:downloadBinaries`, lock URL/SHA256, зависимость `preBuild` |
| WARP | `libam.so`, `libam-go.so`, `libam-quick.so` уже отслеживаются в `engine-warp/src/main/jniLibs/arm64-v8a`; release проверяет их наличие и идентичность backend |
| URnetwork | Workflow скачивает `urnetwork-sdk-*` по закреплённому тегу и SHA-256 в `engine-urnetwork/libs`, удаляет дублирующие `go/*.class`; приложение дополнительно использует `StripGoClassesFromAarTask` |
| sing-box | libbox 1.13.12: download/verify scripts, извлечение `classes.jar` и JNI, выделение и patch общих `go` stubs, удаление `go/*.class` из libbox.jar |
| FPTN | Release собирает `.so` из закреплённых upstream-исходников через общий action `build-fptn` и проверяет совпадение библиотеки в APK с результатом сборки |
| Opera Proxy | Gradle скачивает ARM64 `libopera_proxy.so` по lock; release сравнивает упакованный ELF с подготовленным файлом |
| MASQUE | Общий action `build-masque` собирает закреплённый usque; APK проверяется на соответствие ELF и notice |
| Telegram WSS | Использует существующий WARP SOCKS runtime и Kotlin-обвязку; отдельная native-библиотека для WSS не требуется |
| gfVPN | Gradle `prepareGfVpnSdk` проверяет встроенный архив и два файла, `prepareGfVpnHev` извлекает отдельный HEV из закреплённого AAR; debug/release проверяют состав APK |
| HEV | Release собирает `libhev-ozero-socks5-tunnel.so` из закреплённого upstream commit, с `APP_CFLAGS=-DPKGNAME=hev` и 16 KB alignment |

Для download scripts libbox вне GitHub Actions задайте `GITHUB_REPOSITORY=thesmithmode/Ozero`; аргумент назначения должен сохранять имя asset `libbox.aar`. Полный порядок извлечения и patch Go stubs берите из workflow. Простое добавление исходного AAR в runtime dependencies дублирует классы Go.

`assembleDebug` проверяет компиляцию и упаковку, но не воспроизводит все этапы native-подготовки release и не подтверждает работу каждого транспорта на устройстве. Для installable APK со всеми движками нужны все соответствующие библиотеки из таблицы.

gfVPN не требует от пользователя импорта APK или SDK. Полная сборка требует точного разрешённого vendor-архива; переопределение пути не отменяет проверок. Режим `-Pozero.gfvpn.unitTestsOnly=true` предназначен исключительно для явных JVM-тестов и coverage, а не для создания APK. Подробности и происхождение — [README модуля](../engine-gfvpn/README.md) и его vendor-документация.

После подготовки зависимостей debug-сборка выполняется командой:

```bash
./gradlew :app:assembleDebug
```

APK: `app/build/outputs/apk/debug/`. Эта команда не выполняет подготовку всех внешних артефактов из таблицы.

## Release-конфигурация

Обязательные переменные окружения:

| Переменная | Значение |
|------------|----------|
| `OZERO_KEYSTORE_PATH` | Путь к keystore подписи APK |
| `OZERO_KEYSTORE_PASSWORD` | Пароль keystore |
| `OZERO_KEY_ALIAS` | Alias ключа подписи |
| `OZERO_KEY_PASSWORD` | Пароль ключа |

`VERSION_CODE` задаётся в [gradle.properties](../gradle.properties). `versionName` берётся из `OZERO_VERSION_NAME` или последнего Git-тега `v*.*.*`. Workflow вычисляет версию отдельно и передаёт её сборке.

После native-подготовки и настройки переменных:

```bash
./gradlew :app:assembleRelease
```

APK: `app/build/outputs/apk/release/`. Для публикации используйте существующий release workflow: он также проверяет подпись APK, состав DEX и native-библиотек. Производится один APK; dynamic features не подключены.

### Публикация и ручная установка обновлений

Android-подпись APK используется системой Android для установки пакета. Release workflow публикует APK и `.apk.sha256`, а при наличии `RELEASE_GPG_PRIVATE_KEY` — также отдельную GPG-подпись `.apk.asc`. Приложение не содержит встроенной проверки или установки обновлений: пользователи скачивают APK из GitHub Releases и устанавливают его вручную.

## Native source и готовая библиотека

Для URnetwork CI и выпуск APK используют один [закреплённый AAR](../.github/checksums/urnetwork-sdk.lock). SHA-256 проверяется до подготовки архива, в том числе при попадании в кэш. При обновлении SDK поменяйте тег и хеш вместе.

[binaries.yml](../.github/workflows/binaries.yml) собирает и публикует отдельные native-артефакты. Обновление Kotlin/C++ исходников, публикация `.so` и обновление lock — разные операции. Обычный Gradle использует готовый ByeDPI из lock. При изменении его C/CMake-обвязки соберите все ABI через `Build native binaries` (artifact `byedpi`), обновите только соответствующие URL, SHA-256 и размеры в lock по опубликованному manifest и assets; native-тест проверяет владение дескрипторами, но не заменяет Android Soak. Тег сборки учитывает JNI/CMake и скрипты. Обычный запуск Gradle сам не пересобирает FPTN: изменение C++ в `engine-fptn/src/main/cpp` не запускает CMake. Библиотека должна быть подготовлена до упаковки APK.

Release и workflow `FPTN transport` собирают FPTN через общий action. Ключ native-кэша учитывает Dockerfile, build script, wrapper C++ и сам action; manifest фиксирует Android reference, protocol library и CamouflageTLS. При изменении этих исходников требуется новая сборка. Перед публикацией APK упакованная `.so` побайтно сравнивается с её результатом.

Native build и release используют Ubuntu 22.04. При холодной сборке общий action удаляет неиспользуемые SDK и Docker images, требует минимум 20 GiB свободного места, а после компиляции освобождает промежуточные native-файлы и Docker build cache до сборки APK. Android SDK, NDK и JDK сохраняются. Увеличение timeout не заменяет проверку дискового бюджета.

Release публикует APK и подписи прямо из build job, без промежуточного Actions artifact. Сохранение диагностических отчётов CI необязательно; тесты, coverage и проверка упакованной библиотеки остаются обязательными.

При HTTP 404 загрузчик native-артефактов может использовать GitHub CLI и `GH_TOKEN`/`GITHUB_TOKEN` для приватного release. Токен используется только для распознанных HTTPS GitHub release URL; SHA-256 из lock проверяется и после авторизованной загрузки. Workflow предоставляет собственный токен с разрешением `contents: read`.

## Проверки

Команды выше служат справкой для локальной сборки. Набор автоматических проверок и их назначение перечислены в следующих пунктах.

CI и Release показывают ELF-выравнивание библиотек внутри APK. Совместимость на Android с 16 КБ страницами нужно подтверждать запуском на таком устройстве.

Для изменения транспорта к CI добавляется проверка на Android ARM64: подключение, готовность, передача трафика, reconnect, stop/start и переключение движков. Автоматический x86_64 [Android Soak](../.github/workflows/soak.yml) проверяет маршрутизируемый трафик, переключение Sing-box/ByeDPI и восстановление Wi-Fi; он запускается для релевантных PR в dev и push в dev. Это не проверка реального ARM64-провайдера или всех режимов маршрутизации. Отдельные opt-in проверки описаны в README Opera, Telegram WSS, gfVPN и MASQUE; результаты указывайте только по фактически выполненным тестам.

CodeQL и MobSF сохраняют SARIF-отчёты в CI artifacts. Для приватного репозитория загрузка в GitHub Security включается переменной репозитория `CODE_SCANNING_ENABLED=true` после включения Code Scanning в настройках GitHub; сам анализ от этой переменной не зависит.

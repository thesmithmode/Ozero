# AGENTS.md — Ozero
Само-обучение: новое правило → сюда. Без дублей, ≤100 строк.
## Android-продукт и архитектурный контракт
Видение → [README.md](README.md). Архитектура → [docs/architecture.md](docs/architecture.md). Сборка → [docs/build.md](docs/build.md).
**Нерушимые инварианты:**
- Android: каждый движок = отдельный gradle-модуль `engine-*`; падение одного не валит соседей.
- Android runtime-контракт: `EnginePlugin.start(config, upstream)`. Per-engine UI и DI находятся в `app/`; общая VPN-логика использует контракт.
- Android single-engine = chain длины 1. Новый Android-движок никогда не добавляется файлами в `app/`.
- Единый UI, максимальная изоляция движков.

Эти module-placement и runtime-контракт правила относятся к Android production. Desktop VPN-runtime реализуется в изолированном Gradle-модуле `desktop`; не переносить его код в Android `app/`, `engine-*` или shared-код с Android runtime-эффектом.
## Комментарии в коде — запрет
- НЕ писать комментарии. Code self-documenting через имена.
- Исключение: критическая нетривиальность (subtle invariant, hidden constraint, workaround конкретного бага). One-liner.
- НЕ оставлять ссылки на тикеты/инциденты/фазы (RT.X, E10, F4, JIRA-XXX).
- При правке файла — не удалять существующие why/sentinel-комментарии без доказательства, что они ложные или не критичны.
- Перед commit: `git diff --staged` → убрать подозрительное.
## Чувствительные данные
Репо публичный. Каждая строка индексируется навсегда.
- Никаких user-specific доменов, имён хостов, тестовых юзеров, путей `/root/...`, токенов/ключей.
- Никаких упоминаний инцидентов/людей в коде/доках. Все логи — sanitize (CrashLogStore pattern).
- Перед push: "что узнает посторонний из этого diff?"
## Режим работы
- **Никогда не ждать субагентов или CI без дела.** Простой = нарушение.
- Desktop-разработку этого этапа вести только в `PC` и её дочерних ветках. Не вливать `dev` в `PC`, не изменять `main`, `dev`, Android production code или shared-код с Android runtime-эффектом. Ветка `pc/linux-user-test` неприкосновенна: не checkout, не merge, не push и не удалять её.
- Завершить интеграцию существующих desktop-веток и PR; удалять только доказанно избыточные ветки без уникальных изменений, открытого PR или незакоммиченных правок. gfVPN реализовать последним, но включить в обязательный объём вместе с WARP, sing-box, ByeDPI, FPTN, MasterDNS, MASQUE, Opera, URnetwork и Telegram WSS. Не заменять рабочий runtime заглушкой или Android-only бинарником.
- Обеспечить функциональное и визуальное соответствие Android для десяти движков. Сначала закрыть функциональные блокеры и стабилизировать архитектуру, затем системно доводить покрытие; промежуточная интеграция не требует порога 95%, итоговый релизный gate — не менее 95% строк и ветвлений Kotlin-кода.
- Применять TDD: сначала содержательная проверка дефекта, затем исправление. Не ослаблять существующие assertions, не исключать непокрытый код искусственно и не добавлять тесты без проверяемых утверждений.
- Desktop UI сверять с Android production UI; каждое отступление обосновывать ограничением платформы/runtime. Регрессии проверять через наблюдаемое поведение или протокол, включая установленный пакет там, где ошибка зависит от установки, прав или жизненного цикла.
- Linux VPN-действия обслуживает один долгоживущий root helper через единственное узкое Polkit-действие `org.ozero.vpn.session`; разрешены только фиксированный путь, аргумент `session` и строго проверяемые операции/режимы по IPC. Авторизация действует на broker-процесс текущего сеанса приложения; не добавлять per-engine Polkit actions и не ослаблять правила до общего `yes`/`auth_admin_keep`.
- Ошибка или отмена подключения обязана завершать переход состояния, логировать санитизированную причину с stack trace и восстанавливать изменённую сеть. Проверять эти сценарии на установленном пакете приложения, не только на классах и helper-командах.
- Делить чрезмерно крупные классы и функции, удалять дублирование и костыли, настраивать desktop lint и статический анализ с лимитами размера и сложности. Не менять поведение ради метрик; документировать фактическую архитектуру.
- Проверять безопасное восстановление маршрутов и DNS, kill-switch, IPv4/IPv6, автозапуск, обновление, удаление приложения и санитизированное диагностическое логирование. Реальные VPN-сетевые проверки выполнять через обязательные GitHub Actions; локальная работа допустима только в выделенной среде, не на ПК или VPS пользователя.
- Windows UI должен работать без elevation. Привилегированные операции выполняет изолированный системный компонент с минимальными правами и ограниченным проверяемым IPC; запретить запуск native runtime с повышенными правами из пользовательских каталогов. Проверять recovery и очистку после обновления и удаления.
- Для desktop-изменений не менять и не запускать публикацию Android-релизов. Не публиковать desktop-релиз без отдельного согласования.
- Настройки и профили пока не шифровать. Сохранять существующие меры защиты и ограничивать логи санитаризированными данными.
- Для desktop-интеграции по умолчанию работать самостоятельно. Только по прямому разрешению пользователя допускается до двух параллельных субагентов помимо координатора; делегировать непересекающиеся задачи и интегрировать результат по мере готовности.
## Подход к проблемам
- Минимизировать вопросы к юзеру. Сам исследовать → решать → валидировать.
- Любая проблема: **широкий взгляд первым** → vertical (UI→handler→service→native) + horizontal → **корень**.
- Фиксить корень, не симптом. 3 фикса подряд → пересмотр гипотезы.
- Структурный fix > точечный patch. Корень = workflow → добавить gate.
## Workflow
- Desktop CI: до каждого push локально выполнять compile, форматирование и затронутые тесты; зафиксировать SHA блока и не менять его до завершения CI. Сетевые smoke, package/install и Kotlin проверки — независимые jobs без потери обязательных проверок; вливать блоки последовательно и удалять ветку только после проверки diff/patch-id, PR и незакоммиченных изменений.
- Последнее действие перед Codex PR: удалить все ignored/untracked outputs, включая `.gradle/`, `build/`, `buildSrc/{.gradle,build}/`, `.memory/.venv/`; после очистки ничего не запускать — web update сканирует workspace binaries вне Git diff.
- `.memory/` не коммитить и не пушить отдельным самостоятельным шагом. Если `.memory/` dirty, включать её в ближайший рабочий коммит вместе с кодом/правилами; отдельный memory-коммит только по прямой команде пользователя.
- Android-релизы (вне desktop-задач): merge dev→main БЕЗ сквоша (`git merge --ff` или `--no-ff`), история 1:1 с dev.
- Android-релизы: каждый merge dev→main запускает release.yml и публикует APK; тег `v*.*.*` остаётся ручным override версии. Эти правила не меняют ограничение desktop-задач на ветки `PC`.
## Android-билд
- Один APK (`assembleRelease`), без dynamic features.
- Cold FPTN build: общий action освобождает место, проверяет минимум 20 GiB до Docker build и удаляет native build storage до сборки APK.
- Production APK: только arm64-v8a. x86_64 — отдельный soak-вариант, не обещание поддержки всех движков. Расширение ABI требует всех соответствующих native-артефактов.
- R8 minify+shrink включены, Log.* НЕ стрипаются (proguard-rules.pro).
## Android native libs
- `System.loadLibrary` — **только lazy** через `loadOnce()`. Никогда в `Application.onCreate`/`attachBaseContext`/init-блоках/companion init. Исключение: `OzeroApp.onCreate` с `isEngineWarpProcess()` guard. `libam-go` только в `:engine_warp`, Go runtime URnetwork — в main process. Adaptive VPN загружает собственный закрытый runtime через classloader в `:engine_gfvpn`; не переносить его в main process. Смешение несовместимых Go runtimes недопустимо. [sentinel: `OzeroAppProcessIsolationTest`]
- `loadOnce()` для `libhev-socks5-tunnel` — **только из main thread**, до `serviceScope.launch`. [sentinel: `OzeroVpnServiceLifecycleTest`]
- `libhev-socks5-tunnel.so` — собирать с `APP_CFLAGS=-DPKGNAME=hev` (release.yml + ci.yml). [sentinel: `JniContractTest`]
- `hev.TProxyService` — объявлять **все три** `external fun`: `TProxyStartService(String, Int)`, `TProxyStopService()`, `TProxyGetStats(): LongArray`. [sentinel: `JniContractTest`]
- `loadOnce()` — `catch (e: Throwable)` после специфичных catch-блоков. [sentinel: `TProxyServiceLogTest`]
- ByeDPI CMD mode (`byedpiUseUiMode=false`): args идут **verbatim**, только `trim()`. Никаких авто-suffix (`-Ku -a1 -An`). [sentinel: `ByeDpiBuildManualConfigTest`]
- ByeDPI: `stop()` — `proxy.forceClose()` ДО `job.join()`; native shutdown использует отдельный FD, исходный listener закрывает upstream, guard освобождает только владелец. [sentinel: `ByeDpiEngineTest`]
## Android logging
- `PersistentLoggers.error/warn` — только критичные события (errors, JNI checkpoints для hang-диагностики). На success — запрещено, `Log.i/d` достаточно. Дубль → шум, удалять.
## Коммиты — типовые ловушки
- Удалил вызов → удали импорт. ktlint режет unused imports как errors. Перед commit: `git diff --staged`.
## Тесты — типовые ловушки
- Интерфейс изменился → `grep -r "FakeXxx\|StubXxx"` и обновить все fakes. Compile fail в CI = не обновил.
- VM с StateFlow в `@BeforeEach`: создавать VM **внутри теста** ПОСЛЕ `store.setRaw(...)`. Иначе race.
- Material Icons: только `material-icons-core`. `Icons.Filled.Android/Apps/PhoneAndroid` — нет в core.
## Android per-engine UI
- Каждый engine обязан иметь settings screen в `ui/settings/engines/`. Список движков — `EngineId`, состав модулей — `settings.gradle.kts`.
## Android subprocess proxy
- `engine-masterdns` — subprocess-pattern, но полноценный `EnginePlugin` (`@IntoSet` через `MasterDnsModule`). `libmdnsvpn.so` через `ProcessBuilder`, **не** `System.loadLibrary`.
- Routing: WARP (`socksPort==0`) → subprocess наследует UID (TUN авто). SOCKS-engine → `--socks5-proxy-url socks5://127.0.0.1:<port>`.
## Расследование — порядок (закон)
ПЕРЕД субагентом/advisor/гипотезой:
1. Если доступен `wiki-find`, искать `<тема>`; иначе читать соответствующие `.memory/knowledge/concepts/`. Исторические выводы проверять по текущему коду.
2. Читать `docs/` и README движка; если локально есть `.codex/Контекст/`, также читать соответствующий `*_ANALYSIS.md`.
3. Только если 1-2 не дали ответ — субагент/новые гипотезы.
## Локальные reference impls (`.codex/Контекст/`, не входят в Git)
- `android/` → **URnetwork** (`URNETWORK_INIT_ANALYSIS.md`)
- `PORTAL_WG_v1.4.3/` + `CYBERPORTAL_X-v1.0.2/` → **WARP** (`PORTAL_WG_ANALYSIS.md`)
- `ByeByeDPI-v.1.7.5/` → **ByeDPI**. byedpi submodule pin: `ba532298`.
- `karing/`, `Invizible_Pro*/`, `КИБЕРЩИТ*/`, `ResultV/`, `PortalConnect*/`, `amnezia-{client,vpn}/` — secondary references.
- `Architect.md`, `AUDIT.md`, `PRD.md`, `SPEC.md`, `ПЛАН.md` — проектные документы, не reference.
<!-- === rules:start === -->
## Правила для чистого clone
- Библиотеки/SDK: использовать Context7 MCP, если он доступен; сверять контракт с исходниками и закреплённой версией.
- Тесты: TDD, AAA и содержательные edge cases. Release CI обязан проверять не менее 95% покрытия строк и ветвлений; не исключать непокрытый код искусственно и не ослаблять assertions. Локальные прогоны помогают разработке, но не заменяют обязательную проверку GitHub Actions.
- Android: новые движки — `engine-*` модули; рабочие ветки от `dev`, squash-merge в `dev`, `main` меняется только по команде.
- Git для desktop-задач этого этапа: integration target — `PC`, изменения вести в дочерних ветках; `main` и `dev` не менять.
- Для Android сохранять ресурсы поддерживаемых локалей; текущий список — `LocaleApplier.SUPPORTED_TAGS`, дополнительные XML движков — рядом со `strings.xml`.
- Локальные `.codex/rules/*.md` могут дополнять правила, если присутствуют; в Git их нет.
<!-- === rules:end === -->
## graphify
- Если локально доступны `graphify` и `graphify-out/GRAPH_REPORT.md`: `graphify query/path/explain`, после правок кода — `graphify update .`.
- `.memory/knowledge/concepts/` — project knowledge; пользоваться `.memory/knowledge/index.md`, если локальный индекс существует.

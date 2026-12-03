# AGENTS.md — Ozero
Само-обучение: новое правило → сюда. Без дублей, ≤100 строк.
## Продукт и архитектурный контракт
Видение → [README.md](README.md). Архитектура → [docs/architecture.md](docs/architecture.md). Сборка → [docs/build.md](docs/build.md).
**Нерушимые инварианты:**
- Каждый движок = отдельный gradle-модуль `engine-*`. Падение одного не валит соседей.
- Runtime-контракт: `EnginePlugin.start(config, upstream)`. Per-engine UI и DI находятся в `app/`; общая VPN-логика использует контракт.
- Single-engine = chain длины 1. Новый движок никогда не идёт файлами в `app/`.
- Единый UI, максимальная изоляция движков.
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
- Локальные сборки, тесты, lint и статический анализ в собственной рабочей среде разрешены. Запрещено использовать ПК или VPS пользователя. GitHub Actions остаётся обязательной итоговой проверкой.
## Подход к проблемам
- Минимизировать вопросы к юзеру. Сам исследовать → решать → валидировать.
- Любая проблема: **широкий взгляд первым** → vertical (UI→handler→service→native) + horizontal → **корень**.
- Фиксить корень, не симптом. 3 фикса подряд → пересмотр гипотезы.
- Структурный fix > точечный patch. Корень = workflow → добавить gate.
## Workflow
- Последнее действие перед Codex PR: удалить все ignored/untracked outputs, включая `.gradle/`, `build/`, `buildSrc/{.gradle,build}/`, `.memory/.venv/`; после очистки ничего не запускать — web update сканирует workspace binaries вне Git diff.
- `.memory/` не коммитить и не пушить отдельным самостоятельным шагом. Если `.memory/` dirty, включать её в ближайший рабочий коммит вместе с кодом/правилами; отдельный memory-коммит только по прямой команде пользователя.
- main не трогать без явной команды.
- Merge dev→main: БЕЗ сквоша (`git merge --ff` или `--no-ff`), история 1:1 с dev.
- Релизы: каждый merge dev→main запускает release.yml и публикует APK; тег `v*.*.*` остаётся ручным override версии.
## Билд
- Один APK (`assembleRelease`), без dynamic features.
- Cold FPTN build: общий action освобождает место, проверяет минимум 20 GiB до Docker build и удаляет native build storage до сборки APK.
- Production APK: только arm64-v8a. x86_64 — отдельный soak-вариант, не обещание поддержки всех движков. Расширение ABI требует всех соответствующих native-артефактов.
- R8 minify+shrink включены, Log.* НЕ стрипаются (proguard-rules.pro).
## Native libs
- `System.loadLibrary` — **только lazy** через `loadOnce()`. Никогда в `Application.onCreate`/`attachBaseContext`/init-блоках/companion init. Исключение: `OzeroApp.onCreate` с `isEngineWarpProcess()` guard. `libam-go` только в `:engine_warp`, Go runtime URnetwork — в main process. Adaptive VPN загружает собственный закрытый runtime через classloader в `:engine_gfvpn`; не переносить его в main process. Смешение несовместимых Go runtimes недопустимо. [sentinel: `OzeroAppProcessIsolationTest`]
- `loadOnce()` для `libhev-socks5-tunnel` — **только из main thread**, до `serviceScope.launch`. [sentinel: `OzeroVpnServiceLifecycleTest`]
- `libhev-socks5-tunnel.so` — собирать с `APP_CFLAGS=-DPKGNAME=hev` (release.yml + ci.yml). [sentinel: `JniContractTest`]
- `hev.TProxyService` — объявлять **все три** `external fun`: `TProxyStartService(String, Int)`, `TProxyStopService()`, `TProxyGetStats(): LongArray`. [sentinel: `JniContractTest`]
- `loadOnce()` — `catch (e: Throwable)` после специфичных catch-блоков. [sentinel: `TProxyServiceLogTest`]
- ByeDPI CMD mode (`byedpiUseUiMode=false`): args идут **verbatim**, только `trim()`. Никаких авто-suffix (`-Ku -a1 -An`). [sentinel: `ByeDpiBuildManualConfigTest`]
- ByeDPI: `stop()` — `proxy.forceClose()` ДО `job.join()`; native shutdown использует отдельный FD, исходный listener закрывает upstream, guard освобождает только владелец. [sentinel: `ByeDpiEngineTest`]
## Logging
- `PersistentLoggers.error/warn` — только критичные события (errors, JNI checkpoints для hang-диагностики). На success — запрещено, `Log.i/d` достаточно. Дубль → шум, удалять.
## Коммиты — типовые ловушки
- Удалил вызов → удали импорт. ktlint режет unused imports как errors. Перед commit: `git diff --staged`.
## Тесты — типовые ловушки
- Интерфейс изменился → `grep -r "FakeXxx\|StubXxx"` и обновить все fakes. Compile fail в CI = не обновил.
- VM с StateFlow в `@BeforeEach`: создавать VM **внутри теста** ПОСЛЕ `store.setRaw(...)`. Иначе race.
- Material Icons: только `material-icons-core`. `Icons.Filled.Android/Apps/PhoneAndroid` — нет в core.
## Per-engine UI
- Каждый engine обязан иметь settings screen в `ui/settings/engines/`. Список движков — `EngineId`, состав модулей — `settings.gradle.kts`.
## Subprocess-proxy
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
- Тесты: AAA, exhaustive edge-cases, целевой coverage ≥95%; исполняемые CI-gates определены в `buildSrc` и workflow. Локальные прогоны помогают разработке, но не заменяют обязательную проверку GitHub Actions.
- Новый движок = `engine-*` модуль, не файлы в `app/`.
- Android-разработка: рабочие ветки от `dev`, squash-merge в `dev`, `main` только по команде. Desktop-ограничения перечислены в `Desktop integration gates`.
- Локализация: сохранять ресурсы поддерживаемых локалей; текущий список — `LocaleApplier.SUPPORTED_TAGS`, дополнительные XML движков — рядом со `strings.xml`.
- Локальные `.codex/rules/*.md` могут дополнять правила, если присутствуют; в Git их нет.
<!-- === rules:end === -->
## graphify
- Если локально доступны `graphify` и `graphify-out/GRAPH_REPORT.md`: `graphify query/path/explain`, после правок кода — `graphify update .`.
- `.memory/knowledge/concepts/` — project knowledge; пользоваться `.memory/knowledge/index.md`, если локальный индекс существует.

## Desktop integration gates
- Desktop-код и CI вести в `PC` и дочерних ветках; не менять `main`, `dev`, Android production code или `pc/linux-user-test`.
- Перед каждым push запускать компиляцию, форматирование и затронутые тесты; зафиксировать source SHA и checked tree SHA и не менять проверяемый блок до завершения его CI.
- Child-branch pull requests к PC получают обязательные Desktop route/network, native runtime, package/install, Kotlin test/lint и coverage jobs; не запускать те же проверки повторно на push дочерней ветки.
- Итоговый gate Kotlin-покрытия — не менее 95% строк и ветвлений; не ослаблять assertions, обязательные проверки и область покрытия.

package ru.ozero.desktop.settings

/** Desktop-only runtime and privacy explanations; missing translations fall back to English. */
internal val desktopUrnetworkLabels = mapOf(
    "ur_traffic_unavailable" to mapOf(
        "ru" to "Нет данных",
        "en" to "Unavailable",
    ),
    "ur_traffic_stale" to mapOf(
        "ru" to "Данные не обновлены. Показано последнее значение.",
        "en" to "Update failed. Showing the last value.",
    ),
    "ur_traffic_error" to mapOf(
        "ru" to "Не удалось получить статистику.",
        "en" to "Could not load statistics.",
    ),
    "ur_traffic_loading" to mapOf(
        "ru" to "Загружаем статистику…",
        "en" to "Loading statistics…",
    ),
    "ur_traffic_explanation" to mapOf(
        "ru" to (
            "Неоплаченный трафик по данным сервиса, не локальный трафик ПК. " +
                "Предоставление трафика и история пока недоступны."
            ),
        "en" to (
            "Unpaid traffic reported by the service, not local PC traffic. Providing " +
                "traffic and history are not available yet."
            ),
    ),
    "ur_apply_next" to mapOf(
        "ru" to "Настройки применяются перед следующим подключением.",
        "en" to "Settings apply before the next connection.",
    ),
    "ur_reconnect" to mapOf(
        "ru" to "Изменения вступят в силу после переподключения.",
        "en" to "Changes take effect after reconnecting.",
    ),
    "ur_ip_warning" to mapOf(
        "ru" to (
            "Страница показывает IP браузера; его маршрут может отличаться от маршрута " +
                "URnetwork."
            ),
        "en" to "The page shows the browser IP; its route may differ from URnetwork.",
    ),
    "ur_open_failed" to mapOf(
        "ru" to "Не удалось открыть страницу.",
        "en" to "Could not open the page.",
    ),
    "ur_runtime_title" to mapOf(
        "ru" to "Состояние встроенного компонента",
        "en" to "Built-in component status",
    ),
    "ur_runtime_ok" to mapOf(
        "ru" to "Встроенный runtime доступен на Windows и Linux x64.",
        "en" to "The built-in runtime is available on Windows and Linux x64.",
    ),
    "ur_runtime_unsupported" to mapOf(
        "ru" to (
            "Встроенный runtime поддерживает только Windows и Linux x64; на этой системе " +
                "он недоступен."
            ),
        "en" to (
            "The built-in runtime supports only Windows and Linux x64 and is unavailable " +
                "on this system."
            ),
    ),
    "ur_session" to mapOf(
        "ru" to "Сеанс",
        "en" to "Session",
    ),
    "ur_runtime_failed" to mapOf(
        "ru" to "Ошибка. Подробности смотрите в журнале.",
        "en" to "An error occurred. See the log for details.",
    ),
    "ur_terms_title" to mapOf(
        "ru" to "Условия сервиса",
        "en" to "Service terms",
    ),
    "ur_terms_accepted" to mapOf(
        "ru" to "Условия подтверждены.",
        "en" to "Terms accepted.",
    ),
    "ur_terms_missing" to mapOf(
        "ru" to "Условия ещё не подтверждены.",
        "en" to "Terms have not been accepted.",
    ),
    "ur_terms_review" to mapOf(
        "ru" to "Просмотреть и принять",
        "en" to "Review and accept",
    ),
    "ur_location_next" to mapOf(
        "ru" to "При следующем подключении",
        "en" to "On next connection",
    ),
    "ur_location_current" to mapOf(
        "ru" to "Сейчас выбран",
        "en" to "Currently selected",
    ),
    "ur_location_loading" to mapOf(
        "ru" to "Загрузка регионов…",
        "en" to "Loading regions…",
    ),
    "ur_location_error" to mapOf(
        "ru" to "Не удалось загрузить регионы.",
        "en" to "Could not load regions.",
    ),
    "ur_location_empty" to mapOf(
        "ru" to "Регионы не найдены.",
        "en" to "No regions found.",
    ),
    "ur_location_save_failed" to mapOf(
        "ru" to "Не удалось сохранить регион.",
        "en" to "Could not save the region.",
    ),
    "ur_balance_stale" to mapOf(
        "ru" to "Последние данные: обновление не удалось.",
        "en" to "Showing last data: update failed.",
    ),
    "ur_balance_error" to mapOf(
        "ru" to "Не удалось получить баланс.",
        "en" to "Could not load the balance.",
    ),
    "ur_balance_loading" to mapOf(
        "ru" to "Загрузка баланса…",
        "en" to "Loading balance…",
    ),
    "ur_fixed_hint" to mapOf(
        "ru" to "Один peer вместо пула. При включении в режиме «Авто» будет выбран режим «Веб».",
        "en" to "One peer instead of a pool. Enabling this in Auto selects Web.",
    ),
    "ur_mode_save_failed" to mapOf(
        "ru" to "Не удалось сохранить настройки режима.",
        "en" to "Could not save mode settings.",
    ),
    "ur_direct_title" to mapOf(
        "ru" to "Разрешить прямой IP?",
        "en" to "Allow direct IP?",
    ),
    "ur_direct_warning" to mapOf(
        "ru" to (
            "При отключении усиленной анонимизации провайдер URnetwork может увидеть ваш " +
                "исходный IP."
            ),
        "en" to (
            "If enhanced anonymization is disabled, the URnetwork provider may see your " +
                "original IP."
            ),
    ),
    "ur_allow" to mapOf(
        "ru" to "Разрешить",
        "en" to "Allow",
    ),
    "ur_cancel" to mapOf(
        "ru" to "Отмена",
        "en" to "Cancel",
    ),
    "ur_terms_dialog" to mapOf(
        "ru" to "Условия URnetwork",
        "en" to "URnetwork terms",
    ),
    "ur_terms_description" to mapOf(
        "ru" to (
            "URnetwork использует отдельную учётную запись и сетевой компонент. " +
                "Продолжая, вы принимаете условия URnetwork."
            ),
        "en" to (
            "URnetwork uses a separate account and network component. Continuing means " +
                "accepting URnetwork terms."
            ),
    ),
    "ur_terms_save_failed" to mapOf(
        "ru" to "Не удалось сохранить подтверждение условий.",
        "en" to "Could not save acceptance of the terms.",
    ),
    "ur_accept" to mapOf(
        "ru" to "Принять",
        "en" to "Accept",
    ),
    "ur_state_stopped" to mapOf(
        "ru" to "отключён",
        "en" to "disconnected",
    ),
    "ur_state_starting" to mapOf(
        "ru" to "подключение",
        "en" to "connecting",
    ),
    "ur_state_checking" to mapOf(
        "ru" to "Проверка подключения…",
        "en" to "Checking connection…",
    ),
    "ur_state_unverified" to mapOf(
        "ru" to "подключён, сквозной трафик не подтверждён",
        "en" to "connected; end-to-end traffic is unverified",
    ),
    "ur_state_verified" to mapOf(
        "ru" to "подключён, сквозной трафик подтверждён",
        "en" to "connected; end-to-end traffic is verified",
    ),
    "ur_state_stopping" to mapOf(
        "ru" to "отключение",
        "en" to "disconnecting",
    ),
    "ur_state_failed" to mapOf(
        "ru" to "ошибка",
        "en" to "error",
    ),
    "ur_status_confirmed" to mapOf(
        "ru" to "Интернет проверен при запуске",
        "en" to "Internet checked at startup",
    ),
    "ur_status_failed" to mapOf("ru" to "Ошибка соединения", "en" to "Connection failed"),
    "ur_status_recovering" to mapOf(
        "ru" to "Восстановление: проверка сети…",
        "en" to "Recovering: checking the network…",
    ),
    "ur_status_unconfirmed" to mapOf(
        "ru" to "Доступ в интернет не подтверждён",
        "en" to "Internet access is unverified",
    ),
    "ur_status_local" to mapOf(
        "ru" to "Локальный режим · без внешнего VPN",
        "en" to "Local mode · no external VPN",
    ),
)

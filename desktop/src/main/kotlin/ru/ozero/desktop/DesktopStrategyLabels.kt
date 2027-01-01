package ru.ozero.desktop

import androidx.compose.runtime.Composable
import ru.ozero.app.ui.strategy.StrategyDomainListLabels
import ru.ozero.app.ui.strategy.StrategySavedLabels
import ru.ozero.app.ui.strategy.StrategyScaffoldLabels
import ru.ozero.desktop.settings.desktopString

@Composable
internal fun strategyLabels() = StrategyScaffoldLabels(
    title = desktopString("strategy_test_title"), back = desktopString("settings_back"),
    domainLists = desktopString("domain_lists_title"), savedStrategies = desktopString("saved_strategies_title"),
    fast = desktopString("scan_mode_fast"), deep = desktopString("scan_mode_deep"),
    start = desktopString("strategy_test_start"), stop = desktopString("strategy_test_stop"),
    save = desktopString("saved_strategy_save"), apply = desktopString("strategy_test_apply"),
    candidateBuilding = desktopString("evolution_phase_candidate_building"),
    initialPopulation = desktopString("evolution_phase_initial_population"),
    generation = { current, max -> desktopString("evolution_phase_generation_fmt", current, max) },
    finished = desktopString("evolution_phase_finished"), stagnating = desktopString("evolution_stagnating"),
    population = desktopString("evolution_population_label"),
    settingsTitle = desktopString("strategy_settings_title"),
)

@Composable
internal fun domainLabels() = StrategyDomainListLabels(
    title = desktopString("domain_lists_title"), reset = desktopString("domain_list_reset_defaults"),
    add = desktopString("domain_list_add"), count = { desktopString("domain_list_sites_count", it) },
    delete = desktopString("domain_list_delete"), addTitle = desktopString("domain_list_add_title"),
    name = desktopString("domain_list_name_hint"), sites = desktopString("domain_list_sites_hint"),
    invalid = desktopString("domain_list_invalid_domain"), save = desktopString("domain_list_save"),
    cancel = desktopString("domain_list_cancel"),
)

@Composable
internal fun savedLabels() = StrategySavedLabels(
    savedTitle = desktopString("saved_strategies_title"), addButton = desktopString("saved_strategy_add_button"),
    empty = desktopString("saved_strategies_empty"), historyTitle = desktopString("usage_history_title"),
    historyEmpty = desktopString("usage_history_empty"),
    commandEmpty = desktopString("saved_strategy_command_empty_error"),
    addTitle = desktopString("saved_strategy_add_title"), editTitle = desktopString("saved_strategy_edit_title"),
    renameHint = desktopString("saved_strategy_rename_hint"),
    commandHint = desktopString("saved_strategy_command_hint"),
    save = desktopString("saved_strategy_save"), cancel = desktopString("saved_strategy_cancel"),
    pin = desktopString("saved_strategy_pin"), unpin = desktopString("saved_strategy_unpin"),
    apply = desktopString("saved_strategy_apply"), delete = desktopString("saved_strategy_delete"),
    unverified = desktopString("strategy_staleness_unverified"),
    stale = { desktopString("strategy_staleness_stale_fmt", it) },
    fresh = { desktopString("strategy_staleness_fresh_fmt", it) },
    bestOnNetwork = desktopString("strategy_badge_best_on_network"),
    bestOtherNetwork = desktopString("strategy_badge_best_other_network"),
    justNow = desktopString("strategy_time_just_now"),
    minutesAgo = { desktopString("strategy_time_min_ago_fmt", it) },
    hoursAgo = { desktopString("strategy_time_hour_ago_fmt", it) },
    daysAgo = { desktopString("strategy_time_day_ago_fmt", it) },
)

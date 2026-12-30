"""Source contract for production routes; runtime rendering needs UI tests too."""
import re
import unittest
from functools import lru_cache
from pathlib import Path
from visual_copy_guard import require_no_similar_copy

ROOT = Path(__file__).resolve().parents[2]
ANDROID = 'app/src/main/java/ru/ozero/app/ui/'
DESKTOP = 'desktop/src/main/kotlin/ru/ozero/desktop/'
SHARED = 'shared-ui/src/main/kotlin/ru/ozero/app/ui/'
ROUTING_OWNER = 'shared-ui/src/main/kotlin/ru/ozero/shared/routing/RoutingPolicyScreen.kt'


def clean(source):
    pattern = r'//[^\n]*|/\*[\s\S]*?\*/|"""[\s\S]*?"""|"(?:\\.|[^"\\])*"'
    return re.sub(pattern, lambda m: re.sub(r'[^\n]', ' ', m.group()), source)


def body_span(source, name):
    source = clean(source)
    pattern = r'\bfun\s+(?:<(?:[^<>]|<[^<>]*>)*>\s*)?(?:[\w.]+\.)?' + re.escape(name) + r'\s*\('
    matches = list(re.finditer(pattern, source))
    if len(matches) != 1:
        raise AssertionError(f'expected one function {name}, found {len(matches)}')
    i = matches[0].end()
    depth = 1
    while i < len(source) and depth:
        depth += (source[i] == '(') - (source[i] == ')')
        i += 1
    opening = source.find('{', i)
    if opening < 0 or '=' in source[i:opening]:
        raise AssertionError(f'{name} must have a block body')
    i = opening + 1
    depth = 1
    while i < len(source) and depth:
        depth += (source[i] == '{') - (source[i] == '}')
        i += 1
    if depth:
        raise AssertionError(f'unbalanced body of {name}')
    return opening + 1, i - 1


def body(source, name):
    start, end = body_span(source, name)
    return clean(source)[start:end]


def remove_dead_blocks(code):
    """Discard obvious unreachable blocks and local function declarations, preserving offsets."""
    pattern = re.compile(r'\bif\s*\(\s*false\s*\)\s*\{|'
                         r'\bfun\s+(?:<[^>]*>\s*)?[\w.]+\s*\([^)]*\)'
                         r'\s*(?::\s*[\w?.<>]+\s*)?\{')
    chars = list(code)
    for match in pattern.finditer(code):
        if chars[match.start()].isspace():
            continue
        pos = match.end()
        depth = 1
        while pos < len(chars) and depth:
            depth += (chars[pos] == '{') - (chars[pos] == '}')
            pos += 1
        if depth:
            raise AssertionError('unbalanced unreachable block')
        for index in range(match.start(), pos):
            if chars[index] != '\n':
                chars[index] = ' '
    # Kotlin also permits an unbraced if body. Mask the complete statement,
    # retaining offsets for mutation checks on the original source.
    unbraced = re.compile(r'\bif\s*\(\s*false\s*\)\s*(?![\s{])[^;\n]*')
    for match in unbraced.finditer(''.join(chars)):
        for index in range(match.start(), match.end()):
            if chars[index] != '\n':
                chars[index] = ' '
    return ''.join(chars)


def outer_code(code, openings='({'):
    chars = list(code)
    stack = []
    for index, char in enumerate(code):
        if char in openings:
            stack.append(')' if char == '(' else '}')
            if len(stack) == 1:
                continue
        elif stack and char == stack[-1]:
            stack.pop()
        if stack:
            chars[index] = ' '
    if stack:
        raise AssertionError('unbalanced Kotlin expression')
    return ''.join(chars)


def require_call(source, function, callee, *, nested=False):
    code = remove_dead_blocks(body(source, function))
    pattern = r'(?<![\w.])' + re.escape(callee) + r'\s*(?=[({])'
    if nested:
        if not re.search(pattern, code):
            raise AssertionError(f'{function} must call {callee}')
        return
    root = outer_code(code)
    match = re.search(pattern, root)
    if not match or len(re.findall(pattern, code)) != 1:
        raise AssertionError(f'{function} must call {callee}')
    prefix = root[:match.start()]
    if (re.search(r'\b(?:return|throw)\b', prefix)
            or re.search(r'\bfun\s+\w+\s*\(\s*\)\s*(?::\s*Unit\s*)?=\s*$', prefix)
            or re.search(r'\b(?:if|for|while)\s*\(\s*\)\s*$|\belse\s*$|[?:.]\s*$', prefix)):
        raise AssertionError(f'{function}: expected direct call to {callee}')
    if (re.search(r'\bimport\s+[\w.]+\s+as\s+' + re.escape(callee) + r'\b', clean(source))
            or re.search(r'\b(?:val|var|fun)\s+' + re.escape(callee) + r'\b', prefix)):
        raise AssertionError(f'{function}: shadowed {callee}')


def require_call_mutations(source, function, callee, *, nested=False):
    code = body(source, function)
    start, _ = body_span(source, function)
    match = re.search(r'(?<![\w.])' + re.escape(callee) + r'\s*(?=[({])', code)
    if match is None:
        raise AssertionError(f'{function}: cannot mutate {callee}')
    position = start + match.start()
    end = position + len(callee)
    for replacement in (
        'LocalContractRenderer',
        '/* ' + callee + '() */ LocalContractRenderer',
        'if (false) { ' + callee + '() }; LocalContractRenderer',
        'if (false) ' + callee + '(); LocalContractRenderer',
        'fun unusedContractCall() { ' + callee + '() }; LocalContractRenderer',
    ):
        changed = source[:position] + replacement + source[end:]
        try:
            require_call(changed, function, callee, nested=nested)
        except AssertionError:
            continue
        raise AssertionError(f'{function}: {callee} mutation was accepted')


def require_adapter_call(source, caller, callee):
    nested = (caller, callee) in {
        ('GfVpnSettingsScreen', 'GfVpnSettingsContent'),
        ('GfVpnSettingsScreen', 'gfVpnMainScreen'),
        ('DesktopGfVpnSettingsScreen', 'gfVpnMainScreen'),
        ('WarpMasqueSettingsScreen', 'androidWarpProfile'),
        ('WarpMasqueSettingsScreen', 'androidMasqueProfile'),
        ('AppSettingsWarpTransports', 'AppSettingsWarp'),
        ('AppSettingsWarpTransports', 'AppSettingsMasque'),
        ('AppSettings', 'AppSettingsOverview'),
        ('AppSettingsUrnetwork', 'UrnetworkSharedTrafficRenderer'),
        ('OnboardingContent', 'OnboardingBackupDialogs'),
        ('DesktopAppContent', 'DesktopOnboardingScreen'),
    }
    if caller in {'AppSettingsWarp', 'AppSettingsMasque', 'androidWarpProfile', 'androidMasqueProfile',
                  'desktopWarpProfile', 'desktopMasqueProfile'}:
        # These adapters return state for the shared renderer.
        root = outer_code(body(source, caller))
        if not re.search(r'\breturn\s+' + re.escape(callee) + r'\s*\(\s*\)\s*$', root):
            raise AssertionError(f'{caller} must return {callee}')
        require_no_extra_content(source, caller, callee, ())
        nested = True
    elif caller.startswith('AppSettings') and not nested:
        allowed = ('LaunchedEffect', 'UrnetworkServicesEffect') if caller == 'AppSettingsUrnetwork' else ('LaunchedEffect',)
        require_root_renderer(source, caller, callee, allowed)
    else:
        require_call(source, caller, callee, nested=nested)
    require_call_mutations(source, caller, callee, nested=nested)


def require_no_extra_content(source, function, renderer, allowed):
    code = body(source, function)
    root = outer_code(code)
    if re.search(r'(?<![\w.@])(?:\w+\s*\.\s*)+[A-Z]\w*\s*(?=[({])', root):
        raise AssertionError(f'{function}: qualified root call')
    # Layout owners may legitimately contain UI inside the renderer's content.
    content = re.search(r'\b' + re.escape(renderer) + r'\s*(?:\(\s*\)\s*)?(\{\s*})', root)
    if content:
        code = code[:content.start(1)] + code[content.end(1):]
    declarations = outer_code(clean(source), '(')
    composables = set(re.findall(
        r'@Composable\s+(?:(?:private|internal|public)\s+)?fun\s+(?:[\w.]+\.)?(\w+)'
        r'\s*\(\s*\)\s*(?::\s*Unit\s*)?\{', declarations,
    ))
    composables.update(('Column', 'Row', 'Box', 'Card', 'LazyColumn', 'LazyRow', 'Scaffold',
                        'Surface', 'Text', 'Button', 'Icon', 'AlertDialog'))
    overlays = {
        'AppSettingsByeDpi': {'DesktopByeDpiStrategyScreen'},
        'AppSettingsUrnetwork': {'UrnetworkSharedTrafficRenderer'},
        'BackupScreen': {'CategoryPickerDialog'},
        'DesktopBackupScreen': {'BackupCategoryPicker'},
        'SingboxProfileSettingsScreen': {'SingboxAdvancedScreen'},
        'SingboxEngineSettingsScreen': {'AlertDialog'},
    }
    calls = set(re.findall(r'\b(\w+)\s*(?=[({])', outer_code(code, '(')))
    composables.update(name for name in calls if name.endswith('Screen') and name[0].isupper())
    extra = (calls & composables) - {renderer, *allowed} - overlays.get(function, set())
    if extra:
        raise AssertionError(f'{function}: additional UI {sorted(extra)}')


def require_root_renderer(source, function, renderer, allowed=()):
    """Require one unconditional root renderer and reject extra root UI calls."""
    require_call(source, function, renderer)
    code = body(source, function)
    root = outer_code(code)
    calls = re.findall(r'(?<![\w.@])([A-Z]\w*)\s*(?=[({])', root)
    if calls.count(renderer) != 1 or set(calls) - {renderer, *allowed}:
        raise AssertionError(f'{function}: unexpected root renderers {calls}')
    require_no_extra_content(source, function, renderer, allowed)


def require_logs_ownership(shared, android, desktop):
    opening, _ = body_span(shared, 'SharedLogsScreen')
    signature = clean(shared)[clean(shared).index('fun <T> SharedLogsScreen'):opening]
    if '@Composable' in signature:
        raise AssertionError('SharedLogsScreen must not accept visual slots')
    for source, function in ((android, 'LogsScreenContent'), (desktop, 'DesktopLogsScreen')):
        code = body(source, function)
        if re.search(r'(?<![\w.])(?:Scaffold|TopAppBar|Column|Row|Box|LazyColumn|Text|Icon|'
                     r'DropdownMenu|AlertDialog)\s*(?=[({])', code):
            raise AssertionError(f'{function} must not compose platform layout')


def require_servers_settings_link(source):
    source = re.sub(r'//[^\n]*|/\*[\s\S]*?\*/', '', source)
    pattern = (r'SettingsOverviewLink\s*\(\s*desktopString\("settings_servers_title"\)\s*,'
               r'\s*desktopString\("settings_servers_summary"\)\s*,'
               r'\s*\{\s*onNavigate\(SettingsDestination\.Servers\)\s*}\s*,?\s*\)')
    if len(re.findall(pattern, source)) != 1:
        raise AssertionError('servers settings link must open the servers destination')


def require_backup_dialog_adapter(source):
    require_root_renderer(source, 'BackupScreen', 'SharedBackupScreen', ('OnboardingBackupDialogs',))
    backup = remove_dead_blocks(body(source, 'BackupScreen'))
    if len(re.findall(r'(?<![\w.])OnboardingBackupDialogs\s*\(\s*backup\s*\)', backup)) != 1:
        raise AssertionError('BackupScreen must invoke its dialog adapter exactly once')
    require_root_renderer(source, 'CategoryPickerDialog', 'BackupCategoryPicker')
    code = remove_dead_blocks(body(source, 'OnboardingBackupDialogs'))
    calls = re.findall(r'(?<![\w.@])([A-Z][A-Za-z0-9_]*)\s*(?=[({])', code)
    if calls != ['CategoryPickerDialog']:
        raise AssertionError(f'OnboardingBackupDialogs: unexpected UI calls {calls}')
    local_composables = re.findall(
        r'@Composable\s+(?:(?:private|internal|public)\s+)?fun\s+([A-Za-z_]\w*)\s*\(',
        clean(source),
    )
    for name in local_composables:
        if name == 'CategoryPickerDialog':
            continue
        if re.search(r'(?<![\w.])' + re.escape(name) + r'\s*\(', code):
            raise AssertionError(f'OnboardingBackupDialogs: unexpected local composable {name}')
    for pattern in (
        r'controller\.preview\?\.let\s*\{\s*pending\s*->',
        r'key\s*\(\s*pending\.id\s*\)',
        r'controller\.viewModel\.confirmPreview\s*\(\s*pending\.id\s*,\s*selected\s*\)',
        r'controller\.viewModel\.cancelPreview\s*\(\s*pending\.id\s*\)',
        r'confirmEnabled\s*=\s*!controller\.durableBlocked',
    ):
        if not re.search(pattern, code):
            raise AssertionError('OnboardingBackupDialogs: missing import dialog behavior')


def require_settings_renderer(source):
    require_root_renderer(source, 'SettingsScreenRenderer', 'SettingsScreenFrame')
    code = body(source, 'SettingsScreenRenderer')
    live = remove_dead_blocks(code)
    calls = re.findall(r'(?<![\w.@])([A-Z][A-Za-z0-9_]*)\s*(?=[({])', code)
    live_calls = re.findall(r'(?<![\w.@])([A-Z][A-Za-z0-9_]*)\s*(?=[({])', live)
    if sorted(calls) != ['SettingsOverviewContent', 'SettingsScreenFrame'] or calls != live_calls:
        raise AssertionError(f'SettingsScreenRenderer: unexpected calls {calls}')
    frame = re.search(r'\bSettingsScreenFrame\s*\([^{}]*\)\s*\{', live)
    if frame is None:
        raise AssertionError('missing frame content')
    depth, end = 1, frame.end()
    while end < len(live) and depth:
        depth += (live[end] == '{') - (live[end] == '}')
        end += 1
    if depth or not re.search(r'\bSettingsOverviewContent\s*\(', live[frame.end():end - 1]):
        raise AssertionError('overview must be inside frame content')


def check_singbox_dialog_code(code, allowed, local_composables):
    """Only known dialog entry points may render outside an AlertDialog."""
    chars = list(code)
    for match in re.finditer(r'(?<![\w.])(?:AlertDialog|SingboxConfirmDialog|SingboxSubscriptionEditorDialog)\s*\(', code):
        if chars[match.start()].isspace():
            continue
        pos, depth = match.end(), 1
        while pos < len(code) and depth:
            depth += (code[pos] == '(') - (code[pos] == ')')
            pos += 1
        if depth:
            raise AssertionError('unbalanced AlertDialog')
        for index in range(match.start(), pos):
            if chars[index] != '\n':
                chars[index] = ' '
    for match in re.finditer(r'(?<![\w.@])([A-Za-z][A-Za-z0-9_]*)\s*(?=[({])', ''.join(chars)):
        if (match.group(1)[0].isupper() or match.group(1) in local_composables) and match.group(1) not in allowed:
            raise AssertionError(f'unexpected dialog helper: {match.group(1)}')


def mask_singbox_dialog_slot(code, chars, renderer, local_composables):
    call = re.search(r'(?<![\w.])' + renderer + r'\s*\(', code)
    if call is None:
        raise AssertionError('missing shared screen')
    depth, end = 1, call.end()
    while end < len(code) and depth:
        depth += (code[end] == '(') - (code[end] == ')')
        end += 1
    if depth:
        raise AssertionError('unbalanced shared screen call')
    match = re.search(r'\bextraDialogs\s*=\s*\{', code[call.end():end])
    if match is None:
        raise AssertionError('missing desktop extraDialogs slot')
    start = call.end() + match.start()
    pos = call.end() + match.end()
    nesting = 1
    while pos < end and nesting:
        nesting += (code[pos] == '{') - (code[pos] == '}')
        pos += 1
    if nesting:
        raise AssertionError('unbalanced extraDialogs slot')
    slot_code = code[call.end() + match.end():pos - 1]
    check_singbox_dialog_code(slot_code, {'DesktopSingboxDialogs'}, local_composables)
    for index in range(start, pos):
        if chars[index] != '\n':
            chars[index] = ' '


def require_singbox_adapter_layout(source, function):
    """Reject platform screen layouts, allowing only desktop dialogs."""
    code = remove_dead_blocks(body(source, function))
    chars = list(code)
    if re.search(r'\b(?:extraContent|extraTopActions)\b', code):
        raise AssertionError(f'{function}: obsolete inline screen extension')
    if function == 'SingboxProfileSettingsScreen':
        local_composables = set(re.findall(r'@Composable\s+(?:(?:private|internal|public)\s+)?fun\s+(\w+)\s*\(', clean(source)))
        for renderer in ('DesktopSingboxMain', 'SingboxAdvancedScreen'):
            mask_singbox_dialog_slot(code, chars, renderer, local_composables)
        for helper in ('DesktopSingboxDialogs', 'DesktopSingboxProfileDialog', 'DesktopSingboxStatusDialog',
                       'SingboxEditorDialog', 'SubscriptionDialogs'):
            check_singbox_dialog_code(body(source, helper), {
                'DesktopSingboxProfileDialog', 'DesktopSingboxStatusDialog',
                'SingboxEditorDialog', 'SubscriptionDialogs',
            }, local_composables)
    if function == 'DesktopSingboxMain':
        call = re.search(r'(?<![\w.])SingboxMainScreen\s*\(', code)
        if call is None:
            raise AssertionError('missing shared screen')
        depth, end = 1, call.end()
        while end < len(code) and depth:
            depth += (code[end] == '(') - (code[end] == ')')
            end += 1
        if depth or not re.search(r'\bextraDialogs\s*=\s*extraDialogs\s*,', code[call.end():end]):
            raise AssertionError('missing desktop dialog forwarding')
    layouts = r'(?<![\w.])(?:Column|Row|Box|LazyColumn|LazyRow|Scaffold|Surface|Card|FlowRow|SubcomposeLayout)\s*(?=[({])'
    if re.search(layouts, ''.join(chars)):
        raise AssertionError(f'{function}: platform screen layout outside allowed slots')


ANDROID_ROUTES = {
    'RootNavigationGeneralScreens': {
        'Main': 'MainScreen', 'Settings': 'SettingsScreen', 'AutoModeSettings': 'AutoModeSettingsScreen',
        'Language': 'LanguageScreen', 'Backup': 'BackupScreen', 'Logs': 'LogsScreen',
        'SplitTunnel': 'SplitTunnelScreen', 'Servers': 'ServersScreen', 'About': 'AboutScreen',
        'StatsHistory': 'TrafficStatsScreen',
    },
    'renderEngineDestination': {
        'ByeDpiEngineSettings': 'ByeDpiEngineSettingsScreen', 'UrnetworkEngineSettings': 'UrnetworkEngineSettingsScreen',
        'UrnetworkSharedTraffic': 'UrnetworkSharedTrafficScreen', 'WarpEngineSettings': 'WarpMasqueSettingsScreen',
        'MasqueSettings': 'WarpMasqueSettingsScreen', 'FptnSettings': 'FptnEngineSettingsScreen',
        'OperaSettings': 'OperaEngineSettingsScreen', 'GfVpnSettings': 'ru.ozero.app.ui.settings.engines.GfVpnSettingsScreen',
        'SingboxSettings': 'SingboxEngineSettingsScreen', 'SingboxAdvancedSettings': 'SingboxAdvancedSettingsScreen',
        'StrategyTest': 'StrategyTestScreen',
    },
}

ANDROID_SCREEN_IMPORTS = {
    'AboutScreen': 'about', 'BackupScreen': 'backup', 'LogsScreen': 'logs',
    'ServersScreen': 'servers', 'AutoModeSettingsScreen': 'settings', 'LanguageScreen': 'settings',
    'SettingsScreen': 'settings', 'ByeDpiEngineSettingsScreen': 'settings.engines',
    'FptnEngineSettingsScreen': 'settings.engines', 'OperaEngineSettingsScreen': 'settings.engines',
    'UrnetworkEngineSettingsScreen': 'settings.engines', 'UrnetworkSharedTrafficScreen': 'settings.engines',
    'WarpMasqueSettingsScreen': 'settings.engines', 'SingboxAdvancedSettingsScreen': 'settings.engines.singbox',
    'SingboxEngineSettingsScreen': 'settings.engines.singbox', 'SplitTunnelScreen': 'splittunnel',
    'TrafficStatsScreen': 'stats', 'StrategyTestScreen': 'strategy',
}


def require_android_screen_imports(source):
    imports = re.findall(r'(?m)^\s*import\s+([\w.]+)(?:\s+as\s+(\w+))?\s*$', clean(source))
    for symbol, package in ANDROID_SCREEN_IMPORTS.items():
        owners = [(path, alias) for path, alias in imports if (alias or path.rsplit('.', 1)[-1]) == symbol]
        if owners != [(f'ru.ozero.app.ui.{package}.{symbol}', '')]:
            raise AssertionError(f'{symbol}: unexpected import {owners}')
    if any((alias or path.rsplit('.', 1)[-1]) == 'MainScreen' for path, alias in imports):
        raise AssertionError('MainScreen must resolve in its own package')


def require_android_root_dispatch(source):
    root = body(source, 'RootNavigationScreens')
    if not re.fullmatch(r'\s*if\s*\(\s*!\s*renderEngineDestination\s*\(\s*destination\s*\)\s*\)\s*'
                        r'\{\s*RootNavigationGeneralScreens\s*\(\s*destination\s*,\s*viewModel\s*\)\s*}\s*', root):
        raise AssertionError('expected direct engine dispatch followed by general dispatch')


def require_android_dispatcher(source, function, expected):
    code = body(source, function)
    suffix = r'return\s+true\s*' if function == 'renderEngineDestination' else ''
    switch = re.fullmatch(r'\s*when\s*\(\s*destination\s*\.\s*screen\s*\)\s*\{(.*)}\s*' + suffix, code, re.S)
    if not switch:
        raise AssertionError(f'{function}: expected one screen dispatch')
    branches = outer_code(switch.group(1))
    branch = re.compile(r'TopScreen\s*\.\s*(\w+)\s*->\s*((?:\w+\s*\.\s*)*\w+)\s*\(\s*\)\s*;?')
    routes = [(route, re.sub(r'\s+', '', renderer)) for route, renderer in branch.findall(branches)]
    fallback = r'else\s*->\s*return\s+false' if function == 'renderEngineDestination' else r'else\s*->\s*error\s*\(\s*\)'
    rest = branch.sub('', branches)
    if len(routes) != len(expected) or dict(routes) != expected or not re.fullmatch(r'\s*' + fallback + r'\s*', rest):
        raise AssertionError(f'{function}: unexpected Android routes {routes}')
    for renderer in expected.values():
        name = renderer.rsplit('.', 1)[-1]
        if re.search(r'\b(?:val|var|fun|class|object|typealias|as)\s+' + re.escape(name) + r'\b', clean(source)):
            raise AssertionError(f'{function}: shadowed renderer {name}')
    return [route for route, _ in routes]


def require_android_route_inventory(all_routes):
    enum = clean(read(ANDROID + 'TopScreen.kt'))
    enum_body = re.search(r'enum\s+class\s+TopScreen\s*\{([^}]*)}', enum).group(1)
    if len(all_routes) != len(set(all_routes)) or set(all_routes) != set(re.findall(r'\b[A-Za-z][A-Za-z0-9]*\b', enum_body)):
        raise AssertionError('Android dispatchers must cover TopScreen exactly once')


def require_android_routes(source):
    require_android_screen_imports(source)
    require_android_root_dispatch(source)
    all_routes = []
    for function, expected in ANDROID_ROUTES.items():
        all_routes.extend(require_android_dispatcher(source, function, expected))
    require_android_route_inventory(all_routes)


DESKTOP_SETTINGS_ROUTES = {
    'AppSettings': {
        'null': 'AppSettingsOverview',
        'SettingsDestination.Servers': 'DesktopServers',
        'SettingsDestination.Singbox': 'AppSettingsSingbox',
        'SettingsDestination.Dns': 'DesktopDnsSettingsScreen',
        'SettingsDestination.Fptn': 'AppSettingsFptn',
        'SettingsDestination.ByeDpi': 'AppSettingsByeDpi',
        'SettingsDestination.Warp,SettingsDestination.Masque': 'AppSettingsWarpTransports',
        'SettingsDestination.AutoMode': 'AppSettingsAutoMode',
        'SettingsDestination.Opera': 'AppSettingsOpera',
        'SettingsDestination.GfVpn': 'AppSettingsGfVpn',
        'SettingsDestination.Urnetwork': 'AppSettingsUrnetwork',
        'else': 'AppGeneralSettings',
    },
    'AppGeneralSettings': {
        'SettingsDestination.Logs': 'AppSettingsLogs',
        'SettingsDestination.TrafficStats': 'AppSettingsTrafficStats',
        'SettingsDestination.About': 'DesktopAboutScreen',
        'SettingsDestination.Backup': 'DesktopBackupScreen',
        'SettingsDestination.Language': 'DesktopLanguageScreen',
        'else': 'SettingsDestinationPage',
    },
}


def require_desktop_routes(source):
    branch = re.compile(r'([\w.,]+)->(\w+)\(\)')
    for function, expected in DESKTOP_SETTINGS_ROUTES.items():
        dispatch = re.fullmatch(r'\s*when\s*\(\s*settingsDestination\s*\)\s*\{(.*)}\s*', body(source, function), re.S)
        if not dispatch:
            raise AssertionError(f'{function}: expected a single settings dispatch')
        branches = re.sub(r'\s+', '', outer_code(dispatch.group(1)))
        routes = branch.findall(branches)
        if branch.sub('', branches) or len(routes) != len(expected) or dict(routes) != expected:
            raise AssertionError(f'{function}: unexpected desktop routes {routes}')
    if not re.search(r'else\s*->\s*AppGeneralSettings\s*\(\s*modifier\s*\)\s*}\s*$', body(source, 'AppSettings')):
        raise AssertionError('missing desktop general settings delegation')
    fallback = (r'else\s*->\s*SettingsDestinationPage\s*\(\s*destination\s*=\s*requireNotNull\(settingsDestination\)'
                r'\s*,\s*modifier\s*=\s*modifier\s*,?\s*\)\s*}\s*$')
    if not re.search(fallback, body(source, 'AppGeneralSettings')):
        raise AssertionError('unexpected desktop fallback')


def require_route(source, function, route, callee):
    pattern = route + r'\s*->\s*(?:[\w.]+\.)?' + re.escape(callee) + r'\s*\('
    if not re.search(pattern, body(source, function)):
        raise AssertionError(f'{function}: route must render {callee}')


def require_owner(sources, symbol, expected):
    declaration = (r'\bfun\s+(?:<(?:[^<>]|<[^<>]*>)*>\s*)?'
                   r'(?:[\w.]+\.)?' + re.escape(symbol) + r'\s*\(')
    owners = [path for path, source in sources.items() if symbol in source
              for _ in re.finditer(declaration, clean(source))]
    if owners != [expected]:
        raise AssertionError(f'{symbol}: owners {owners}, expected {expected}')


@lru_cache(maxsize=None)
def compact(source):
    return re.sub(r'\s+', '', clean(source))


def require_no_copy(sources, symbol, owner):
    implementation = compact(body(sources[owner], symbol))
    if not implementation:
        raise AssertionError(f'{symbol}: empty shared renderer')
    for path, source in sources.items():
        if path != owner and '{' + implementation + '}' in compact(source):
            raise AssertionError(f'{symbol}: duplicated body in {path}')


def require_shared_renderer(sources, symbol, owner):
    require_owner(sources, symbol, owner)
    require_no_copy(sources, symbol, owner)
    if owner != ROUTING_OWNER and symbol not in ('WarpProfileScreen', 'WarpEditScreen', 'MasqueScreenContent'):
        sources = {path: source for path, source in sources.items()
                   if path == owner or path.startswith(('app/src/main/', 'desktop/src/main/'))}
    require_no_similar_copy(sources, symbol, owner)


def read(path):
    return (ROOT / path).read_text(encoding='utf-8')


def shared_owners():
    return {'SharedOnboardingScreen': 'onboarding/OnboardingPages.kt',
            'SharedServersScreen': 'servers/SharedServersScreen.kt',
            'OnboardingBackup': 'onboarding/OnboardingPages.kt',
            'SettingsScreenRenderer': 'settings/SettingsScreenFrame.kt',
            'SettingsScreenFrame': 'settings/SettingsScreenFrame.kt',
            'SettingsOverviewContent': 'settings/SettingsOverviewContent.kt',
            'SharedTrafficStatsScreen': 'stats/SharedTrafficStatsScreen.kt',
            'SingboxAdvancedScreen': 'settings/engines/SingboxAdvancedScreen.kt',
            'SingboxMainScreen': 'settings/engines/SingboxMainScreen.kt',
            'SingboxMainGroupItem': 'settings/engines/SingboxMainScreen.kt',
            'SingboxMainProfileItem': 'settings/engines/SingboxMainScreen.kt',
            'SingboxSettingsContent': 'settings/engines/SingboxSettingsContent.kt',
            'SingboxSubscriptionHeader': 'settings/engines/SingboxSubscriptionHeader.kt',
            'SingboxProfileSelectionRow': 'settings/engines/SingboxSelectionRows.kt',
            'SharedLogsScreen': 'logs/SharedLogsScreen.kt',
            'BackupScreenContent': 'backup/BackupScreenContent.kt',
            'SharedBackupScreen': 'backup/BackupScreenContent.kt',
            'SharedAboutScreen': 'about/AboutContent.kt',
            'FptnSharedScreen': 'settings/engines/FptnSharedScreen.kt',
            'FptnSettingsContent': 'settings/engines/FptnSettingsContent.kt',
            'FptnSniContent': 'settings/engines/FptnSniContent.kt',
            'AboutContent': 'about/AboutContent.kt',
            'SharedLanguageScreen': 'settings/LanguageScreenContent.kt',
            'LanguageList': 'settings/LanguageList.kt',
            'LanguageRow': 'settings/SettingsRows.kt',
            'AlwaysOnVpnBanner': 'settings/SettingsNetworkSecurityContent.kt',
            'SettingsError': 'settings/SettingsNetworkSecurityContent.kt',
            'SharedAutoModeScreen': 'settings/SharedAutoModeScreen.kt',
            'OperaSettingsScreen': 'settings/engines/OperaSettingsContent.kt',
            'SharedByeDpiSettingsScreen': 'settings/engines/SharedByeDpiSettingsScreen.kt',
            'SettingsNetworkContent': 'settings/SettingsNetworkSecurityContent.kt',
            'SettingsSecurityContent': 'settings/SettingsNetworkSecurityContent.kt',
            'WarpProfileScreen': 'settings/engines/WarpProfileScreen.kt',
            'WarpEditScreen': 'settings/engines/WarpEditScreen.kt',
            'GfVpnSettingsContent': 'settings/engines/GfVpnMainScreen.kt',
            'UrnetworkSettingsScreen': 'settings/engines/UrnetworkSettingsScreen.kt',
            'UrnetworkReadyContent': 'settings/engines/UrnetworkLocationScreen.kt',
            'UrnetworkDisconnectedContent': 'settings/engines/UrnetworkSettingsCard.kt',
            'UrnetworkLoadingContent': 'settings/engines/UrnetworkSettingsCard.kt',
            'UrnetworkSharedTrafficRenderer': 'settings/engines/UrnetworkSharedTrafficRenderer.kt',
            'WarpMasqueSettingsContent': 'settings/engines/WarpMasqueSettingsContent.kt',
            'MasqueScreenContent': 'settings/engines/MasqueScreenContent.kt'}


class SharedRoutes(unittest.TestCase):
    def test_warp_renderers_reject_renamed_modified_copies(self):
        for symbol, filename in (
            ('WarpProfileScreen', 'WarpProfileScreen.kt'),
            ('WarpEditScreen', 'WarpEditScreen.kt'),
            ('MasqueScreenContent', 'MasqueScreenContent.kt'),
        ):
            owner = SHARED + 'settings/engines/' + filename
            source = read(owner)
            renamed = source.replace('fun ' + symbol + '(', 'fun AlternateWarp(', 1)
            start, end = body_span(renamed, 'AlternateWarp')
            original_body = renamed[start:end]
            changed_body = re.sub(r'\bModifier\b', 'AlternateModifier', original_body, count=1)
            self.assertNotEqual(source, renamed)
            self.assertNotEqual(original_body, changed_body)
            copy = renamed[:start] + changed_body + renamed[end:]
            for root in (ANDROID, DESKTOP, SHARED):
                with self.subTest(symbol=symbol, root=root), self.assertRaises(AssertionError):
                    require_shared_renderer({owner: source, root + 'AlternateWarp.kt': copy}, symbol, owner)

    def test_about_has_no_platform_content_or_visual_slots(self):
        def check_adapter(source, function, allowed):
            require_root_renderer(source, function, 'SharedAboutScreen', allowed)
            self.assertEqual(1, clean(source).count('@Composable'))
            self.assertNotRegex(body(source, function), r'\b(?:Text|Button|TextButton|Column|Row|Box|Icon)\s*[(\{]')
            self.assertNotRegex(body(source, function), r'\)\s*\{')

        for path, function, allowed in (
            (ANDROID + 'about/AboutScreen.kt', 'AboutScreen', ('BackHandler',)),
            (DESKTOP + 'settings/DesktopAboutScreen.kt', 'DesktopAboutScreen', ()),
        ):
            source = read(path)
            check_adapter(source, function, allowed)
            start, end = body_span(source, function)
            for replacement in ('SharedAboutScreen() { LocalCopy() }',
                                'SharedAboutScreen(details = { Text("extra") })',
                                'LocalCopy()'):
                changed = source[:start] + replacement + source[end:]
                with self.subTest(path=path, replacement=replacement), self.assertRaises(AssertionError):
                    check_adapter(changed, function, allowed)

        shared = read(SHARED + 'about/AboutContent.kt')
        self.assertNotRegex(clean(shared), r'@Composable\s*\(')
        require_root_renderer(shared, 'SharedAboutScreen', 'SharedLeafScreen')
        require_root_renderer(shared, 'AboutContent', 'Column')
        for function, callee in [('SharedAboutScreen', 'AboutContent'), ('AboutContent', 'Row'),
                                 ('AboutContent', 'Box'), ('AboutContent', 'Icon')]:
            require_call(shared, function, callee, nested=True)
            require_call_mutations(shared, function, callee, nested=True)

    def test_servers_callbacks_reject_other_destinations_and_lost_back(self):
        android = read(ANDROID + 'RootNavigationScreens.kt')
        android_pattern = r'onOpenServers\s*=\s*\{\s*destination\.open\(TopScreen\.Servers\)\s*}'
        self.assertRegex(body(android, 'RootNavigationGeneralScreens'), android_pattern)
        for replacement in ('TopScreen.SingboxSettings', 'TopScreen.About'):
            changed = android.replace('onOpenServers = { destination.open(TopScreen.Servers) }',
                                      'onOpenServers = { destination.open(' + replacement + ') }', 1)
            with self.assertRaises(AssertionError):
                self.assertRegex(body(changed, 'RootNavigationGeneralScreens'), android_pattern)
        desktop = read(DESKTOP + 'DesktopAppSettingsContent.kt')
        desktop_pattern = (r'SettingsDestination\.Servers\s*->\s*DesktopServers\s*\('
                           r'\s*onBack\s*=\s*navigationState::back\s*,\s*modifier\s*=\s*modifier\s*\)')
        self.assertRegex(body(desktop, 'AppSettings'), desktop_pattern)
        for original, replacement in (('onBack = navigationState::back', 'onBack = {}'),
                                      ('modifier = modifier', 'modifier = Modifier')):
            anchor = 'DesktopServers(onBack = navigationState::back, modifier = modifier)'
            self.assertIn(anchor, desktop)
            changed = desktop.replace(anchor, anchor.replace(original, replacement), 1)
            with self.assertRaises(AssertionError):
                self.assertRegex(body(changed, 'AppSettings'), desktop_pattern)

    def test_servers_settings_link_rejects_replacement(self):
        source = read(DESKTOP + 'DesktopSettingsPage.kt')
        require_servers_settings_link(source)
        for original, replacement in (
            ('onNavigate(SettingsDestination.Servers)', 'onNavigate(SettingsDestination.Singbox)'),
            ('onNavigate(SettingsDestination.Servers)', 'onNavigate(SettingsDestination.About)'),
            ('desktopString("settings_servers_title")', 'desktopString("settings_title")'),
        ):
            self.assertIn(original, source)
            with self.assertRaises(AssertionError):
                require_servers_settings_link(source.replace(original, replacement, 1))

    def test_android_routes_and_adapters(self):
        nav = read(ANDROID + 'RootNavigationScreens.kt')
        require_android_routes(nav)
        for route, screen in [('Settings', 'SettingsScreen'), ('Logs', 'LogsScreen'), ('Backup', 'BackupScreen'),
                              ('WarpEngineSettings', 'WarpMasqueSettingsScreen'),
                              ('MasqueSettings', 'WarpMasqueSettingsScreen'), ('Language', 'LanguageScreen'),
                              ('About', 'AboutScreen'), ('Servers', 'ServersScreen'), ('FptnSettings', 'FptnEngineSettingsScreen'),
                              ('AutoModeSettings', 'AutoModeSettingsScreen'), ('OperaSettings', 'OperaEngineSettingsScreen'),
                              ('ByeDpiEngineSettings', 'ByeDpiEngineSettingsScreen'),
                              ('GfVpnSettings', 'GfVpnSettingsScreen'),
                              ('UrnetworkEngineSettings', 'UrnetworkEngineSettingsScreen'),
                              ('SingboxSettings', 'SingboxEngineSettingsScreen'),
                              ('SingboxAdvancedSettings', 'SingboxAdvancedSettingsScreen'), ('StatsHistory', 'TrafficStatsScreen')]:
            with self.subTest(route=route):
                route_pattern = r'TopScreen\.' + route
                owner = next(name for name, routes in ANDROID_ROUTES.items() if route in routes)
                require_route(nav, owner, route_pattern, screen)
                branch = re.compile('(' + route_pattern + r'\s*->\s*(?:[\w.]+\.)?)' + re.escape(screen) + r'(?=\s*\()')
                changed, count = branch.subn(r'\1LocalContractRenderer', nav, count=1)
                self.assertEqual(count, 1)
                with self.assertRaises(AssertionError):
                    require_route(changed, owner, route_pattern, screen)
        for path, caller, callee in [
            ('servers/ServersScreen.kt', 'ServersScreen', 'ServersScreenContent'),
            ('servers/ServersScreen.kt', 'ServersScreenContent', 'SharedServersScreen'),
            ('stats/TrafficStatsScreen.kt', 'TrafficStatsScreen', 'TrafficStatsScreenContent'),
            ('stats/TrafficStatsScreen.kt', 'TrafficStatsScreenContent', 'SharedTrafficStatsScreen'),
            ('logs/LogsScreen.kt', 'LogsScreen', 'LogsScreenContent'),
            ('logs/LogsScreen.kt', 'LogsScreenContent', 'SharedLogsScreen'),
            ('backup/BackupScreen.kt', 'BackupScreen', 'SharedBackupScreen'),
            ('about/AboutScreen.kt', 'AboutScreen', 'SharedAboutScreen'),
            ('settings/engines/FptnEngineSettingsScreen.kt', 'FptnEngineSettingsScreen', 'FptnSharedScreen'),
            ('settings/engines/WarpMasqueSettingsScreen.kt', 'WarpMasqueSettingsScreen', 'WarpMasqueSettingsContent'),
            ('settings/engines/WarpMasqueSettingsScreen.kt', 'WarpMasqueSettingsScreen', 'androidWarpProfile'),
            ('settings/engines/WarpMasqueSettingsScreen.kt', 'WarpMasqueSettingsScreen', 'androidMasqueProfile'),
            ('settings/engines/MasqueSettingsScreen.kt', 'androidMasqueProfile', 'MasqueProfileState'),
            ('settings/AutoModeSettingsScreen.kt', 'AutoModeSettingsScreen', 'SharedAutoModeScreen'),
            ('settings/engines/OperaEngineSettingsScreen.kt', 'OperaEngineSettingsScreen', 'OperaSettingsScreen'),
            ('settings/engines/ByeDpiEngineSettingsScreen.kt', 'ByeDpiEngineSettingsScreen', 'SharedByeDpiSettingsScreen'),
            ('settings/engines/singbox/SingboxAdvancedSettingsScreen.kt', 'SingboxAdvancedSettingsScreen', 'SingboxAdvancedScreen'),
            ('settings/SettingsScreen.kt', 'SettingsScreen', 'SettingsScreenContent'),
            ('settings/SettingsScreen.kt', 'SettingsScreenContent', 'SettingsScreenRenderer'),
            ('settings/engines/WarpEngineSettingsScreen.kt', 'androidWarpProfile', 'WarpProfileState'),
            ('settings/engines/GfVpnSettingsScreen.kt', 'GfVpnSettingsScreen', 'GfVpnSettingsContent'),
            ('settings/engines/GfVpnSettingsScreen.kt', 'GfVpnSettingsScreen', 'gfVpnMainScreen'),
            ('settings/engines/UrnetworkEngineSettingsScreen.kt', 'UrnetworkEngineSettingsScreen', 'UrnetworkSettingsScreen'),
            ('settings/engines/UrnetworkSharedTrafficScreen.kt', 'UrnetworkSharedTrafficContent', 'UrnetworkSharedTrafficRenderer'),
            ('settings/LanguageScreen.kt', 'LanguageScreen', 'LanguageScreenContent'),
            ('settings/LanguageScreen.kt', 'LanguageScreenContent', 'SharedLanguageScreen'),
        ]:
            with self.subTest(caller=caller, callee=callee):
                source = read(ANDROID + path)
                require_adapter_call(source, caller, callee)

    def test_desktop_routes_and_adapters(self):
        nav = read(DESKTOP + 'DesktopAppSettingsContent.kt')
        require_desktop_routes(nav)
        for function, routes in DESKTOP_SETTINGS_ROUTES.items():
            start, end = body_span(nav, function)
            for callee in routes.values():
                changed, count = re.subn(r'\b' + callee + r'(?=\s*\()', 'LocalContractRenderer', nav[start:end])
                self.assertEqual(count, 1)
                with self.subTest(function=function, callee=callee), self.assertRaises(AssertionError):
                    require_desktop_routes(nav[:start] + changed + nav[end:])
        for path, caller, callee in [
            ('settings/DesktopServersAdapter.kt', 'DesktopServers', 'SharedServersScreen'),
            ('DesktopAppSettingsContent.kt', 'AppSettingsTrafficStats', 'DesktopTrafficStatsScreen'),
            ('settings/DesktopTrafficStatsScreen.kt', 'DesktopTrafficStatsScreen', 'SharedTrafficStatsScreen'),
            ('DesktopAppSettingsContent.kt', 'AppSettingsLogs', 'DesktopLogsScreen'),
            ('DesktopLogsScreen.kt', 'DesktopLogsScreen', 'SharedLogsScreen'),
            ('DesktopBackupScreen.kt', 'DesktopBackupScreen', 'SharedBackupScreen'),
            ('settings/DesktopAboutScreen.kt', 'DesktopAboutScreen', 'SharedAboutScreen'),
            ('DesktopAppSettingsContent.kt', 'AppSettingsFptn', 'FptnDesktopSettingsScreen'),
            ('settings/FptnDesktopSettingsScreen.kt', 'FptnDesktopSettingsScreen', 'FptnSharedScreen'),
            ('DesktopWarpTransportSettings.kt', 'AppSettingsWarpTransports', 'WarpMasqueSettingsContent'),
            ('DesktopWarpTransportSettings.kt', 'AppSettingsWarpTransports', 'AppSettingsWarp'),
            ('DesktopWarpTransportSettings.kt', 'AppSettingsWarpTransports', 'AppSettingsMasque'),
            ('DesktopAppSettingsContent.kt', 'AppSettingsWarp', 'desktopWarpProfile'),
            ('DesktopAppSettingsContent.kt', 'AppSettingsMasque', 'desktopMasqueProfile'),
            ('settings/DesktopMasqueSettingsScreen.kt', 'desktopMasqueProfile', 'MasqueProfileState'),
            ('settings/DesktopLanguageScreen.kt', 'DesktopLanguageScreen', 'SharedLanguageScreen'),
            ('DesktopAppSettingsContent.kt', 'AppSettingsAutoMode', 'DesktopAutoModeSettingsScreen'),
            ('settings/DesktopAutoModeSettingsScreen.kt', 'DesktopAutoModeSettingsScreen', 'SharedAutoModeScreen'),
            ('DesktopAppSettingsContent.kt', 'AppSettingsOpera', 'DesktopOperaSettingsScreen'),
            ('DesktopAppSettingsContent.kt', 'AppSettingsByeDpi', 'ByeDpiDesktopSettingsScreen'),
            ('ByeDpiDesktopSettingsScreen.kt', 'ByeDpiDesktopSettingsScreen', 'DesktopByeDpiSettingsEditor'),
            ('settings/DesktopByeDpiSettings.kt', 'DesktopByeDpiSettingsEditor', 'SharedByeDpiSettingsScreen'),
            ('DesktopAppSettingsContent.kt', 'AppSettingsSingbox', 'SingboxProfileSettingsScreen'),
            ('settings/DesktopOperaSettingsScreen.kt', 'DesktopOperaSettingsScreen', 'OperaSettingsScreen'),
            ('DesktopAppSettingsContent.kt', 'AppSettings', 'AppSettingsOverview'),
            ('DesktopAppSettingsContent.kt', 'AppSettingsOverview', 'SettingsPage'),
            ('DesktopSettingsPage.kt', 'SettingsPage', 'SettingsScreenRenderer'),
            ('settings/WarpProfileSettingsScreen.kt', 'desktopWarpProfile', 'WarpProfileState'),
            ('DesktopAppSettingsContent.kt', 'AppSettingsGfVpn', 'DesktopGfVpnSettingsScreen'),
            ('settings/DesktopGfVpnSettingsScreen.kt', 'DesktopGfVpnSettingsScreen', 'GfVpnSettingsContent'),
            ('settings/DesktopGfVpnSettingsScreen.kt', 'DesktopGfVpnSettingsScreen', 'gfVpnMainScreen'),
            ('DesktopAppSettingsContent.kt', 'AppSettingsUrnetwork', 'UrnetworkDesktopSettingsScreen'),
            ('settings/UrnetworkDesktopSettingsScreen.kt', 'UrnetworkDesktopSettingsScreen', 'UrnetworkSettingsScreen'),
            ('DesktopAppSettingsContent.kt', 'AppSettingsUrnetwork', 'UrnetworkSharedTrafficRenderer'),
        ]:
            with self.subTest(caller=caller, callee=callee):
                source = read(DESKTOP + path)
                require_adapter_call(source, caller, callee)

    def test_onboarding_production_routes_and_shared_blocks(self):
        for path, caller, callee in (
            (ANDROID + 'onboarding/OnboardingScreen.kt', 'OnboardingScreen', 'OnboardingContent'),
            (ANDROID + 'onboarding/OnboardingScreen.kt', 'OnboardingContent', 'OnboardingContentInternal'),
            (ANDROID + 'onboarding/OnboardingScreen.kt', 'OnboardingContent', 'OnboardingBackupDialogs'),
            (ANDROID + 'onboarding/OnboardingScreen.kt', 'OnboardingContentInternal', 'SharedOnboardingScreen'),
            (DESKTOP + 'DesktopAppContent.kt', 'DesktopAppContent', 'DesktopOnboardingScreen'),
            (DESKTOP + 'DesktopOnboardingScreen.kt', 'DesktopOnboardingScreen', 'SharedOnboardingScreen'),
            (SHARED + 'onboarding/OnboardingPages.kt', 'SharedOnboardingScreen', 'SharedOnboardingPager'),
            (SHARED + 'onboarding/OnboardingPages.kt', 'SharedOnboardingScreen', 'OnboardingLanguage'),
            (SHARED + 'onboarding/OnboardingPages.kt', 'SharedOnboardingScreen', 'OnboardingBackup'),
            (SHARED + 'onboarding/OnboardingPages.kt', 'OnboardingBackup', 'SharedBackupScreen'),
        ):
            with self.subTest(caller=caller, callee=callee):
                source = read(path)
                if path.startswith(SHARED):
                    require_call(source, caller, callee, nested=True)
                    require_call_mutations(source, caller, callee, nested=True)
                else:
                    require_adapter_call(source, caller, callee)
        for path, caller in (
            (ANDROID + 'onboarding/OnboardingScreen.kt', 'OnboardingContentInternal'),
            (DESKTOP + 'DesktopOnboardingScreen.kt', 'DesktopOnboardingScreen'),
        ):
            code = clean(read(path))
            for renderer in ('Column', 'Row', 'Text', 'Button', 'OutlinedButton', 'OnboardingLanguage',
                             'SetupExplanation', 'SharedOnboardingPager', 'BackupScreen'):
                self.assertNotRegex(code, r'(?<![\w.])' + renderer + r'\s*\(')

        shared = read(SHARED + 'onboarding/OnboardingPages.kt')
        page_code = remove_dead_blocks(body(shared, 'SharedOnboardingScreen'))
        for page in ('Intro', 'Permissions'):
            pattern = r'OnboardingPage\.' + page + r'\s*->\s*SetupExplanation\s*\('
            self.assertRegex(page_code, pattern)
            mutated = re.sub(pattern, 'OnboardingPage.' + page + ' -> LocalPage(', page_code, count=1)
            with self.assertRaises(AssertionError):
                self.assertRegex(mutated, pattern)
        backup_code = remove_dead_blocks(body(shared, 'OnboardingBackup'))
        for argument in ('warning = null', 'importOnly = true', 'showTopBar = false'):
            self.assertIn(argument, backup_code)
            with self.assertRaises(AssertionError):
                self.assertIn(argument, backup_code.replace(argument, 'replaced', 1))
        gate = clean(read(ANDROID + 'launcher/OnboardingGate.kt'))
        route = r'onboardingContent\s*=\s*\{\s*onCompleted\s*->\s*OnboardingScreen\s*\('
        self.assertRegex(gate, route)
        with self.assertRaises(AssertionError):
            self.assertRegex(re.sub(route, 'onboardingContent = { onCompleted -> LocalPage(', gate, count=1), route)

    def test_backup_dialog_contract_rejects_replacement_and_extra_ui(self):
        source = read(ANDROID + 'backup/BackupScreen.kt')
        require_backup_dialog_adapter(source)
        for original, replacement in (
            ('OnboardingBackupDialogs(backup)', 'LocalDialogs(backup)'),
            ('OnboardingBackupDialogs(backup)', 'OnboardingBackupDialogs(backup); OnboardingBackupDialogs(backup)'),
            ('OnboardingBackupDialogs(backup)', 'OnboardingBackupDialogs(backup); Column {}'),
            ('CategoryPickerDialog(', 'LocalDialog('),
            ('CategoryPickerDialog(', 'CategoryPickerDialog(); Column {}; CategoryPickerDialog('),
            ('controller.viewModel.confirmPreview(pending.id, selected)', 'otherAction()'),
            ('controller.viewModel.cancelPreview(pending.id)', 'otherAction()'),
        ):
            # The export dialog precedes the import dialog in this source.
            if original == 'CategoryPickerDialog(':
                start, _ = body_span(source, 'OnboardingBackupDialogs')
                position = source.index(original, start)
                changed = source[:position] + source[position:].replace(original, replacement, 1)
            else:
                changed = source.replace(original, replacement, 1)
            self.assertNotEqual(source, changed)
            with self.subTest(replacement=replacement), self.assertRaises(AssertionError):
                require_backup_dialog_adapter(changed)
        extra = source.replace('controller.preview?.let { pending ->',
                               'extraPlatformContent(); controller.preview?.let { pending ->', 1)
        extra += '\n@Composable fun extraPlatformContent() { Column {} }\n'
        self.assertNotEqual(source, extra)
        with self.assertRaises(AssertionError):
            require_backup_dialog_adapter(extra)
        start, _ = body_span(source, 'CategoryPickerDialog')
        position = source.index('BackupCategoryPicker(', start)
        changed = source[:position] + source[position:].replace('BackupCategoryPicker(', 'LocalPicker(', 1)
        with self.assertRaises(AssertionError):
            require_backup_dialog_adapter(changed)
        with self.assertRaises(AssertionError):
            require_root_renderer('fun Other() { SharedBackupScreen(); OnboardingBackupDialogs(backup) }',
                                  'Other', 'SharedBackupScreen')

    def test_onboarding_backup_uses_common_state_only_on_backup_page(self):
        screen = read(ANDROID + 'onboarding/OnboardingScreen.kt')
        code = remove_dead_blocks(body(screen, 'OnboardingContent'))
        gate = r'if\s*\(\s*pageIndex\s*==\s*2\s*\)\s*rememberOnboardingBackupController\s*\('
        self.assertRegex(code, gate)
        with self.assertRaises(AssertionError):
            self.assertRegex(re.sub(gate, 'rememberOnboardingBackupController(', code, count=1), gate)
        self.assertRegex(code, r'if\s*\(\s*backup\s*!=\s*null\s*\)\s*OnboardingBackupDialogs\s*\(')
        backup = read(ANDROID + 'backup/BackupScreen.kt')
        require_backup_dialog_adapter(backup)
        require_call(backup, 'BackupScreen', 'rememberOnboardingBackupController', nested=True)
        require_call(backup, 'BackupScreen', 'OnboardingBackupDialogs')
        require_call_mutations(backup, 'BackupScreen', 'rememberOnboardingBackupController', nested=True)
        require_call_mutations(backup, 'BackupScreen', 'OnboardingBackupDialogs')
        for field in ('preview', 'receipt', 'durableBlocked', 'uiState'):
            self.assertEqual(len(re.findall(r'viewModel\.' + field + r'\.collectAsStateWithLifecycle\s*\(', clean(backup))), 1)

    def test_urnetwork_runtime_defaults_to_system_vault(self):
        engine = DESKTOP + 'engines/urnetwork/'
        bootstrap = read(engine + 'UrnetworkDesktopAuthBootstrapper.kt')
        host = read(engine + 'UrnetworkDesktopHostAdapter.kt')
        session = read(engine + 'UrnetworkDesktopSdkSession.kt')
        self.assertIn('vault: UrnetworkCredentialVault = urnetworkCredentialVault(storageDirectory)', bootstrap)
        self.assertIn('credentialVault: UrnetworkCredentialVault = urnetworkCredentialVault(storageDirectory)', session)

        def require_host_vault(source):
            code = clean(source)
            self.assertRegex(code, r'credentialVault:\s*UrnetworkCredentialVault\?\s*=\s*null')
            self.assertRegex(code, r'private\s+val\s+sessionCredentialVault\s+by\s+lazy\s*\{\s*'
                                   r'credentialVault\s*\?:\s*urnetworkCredentialVault\(storageDirectory\)\s*\}')
            for entry in ('start', 'prepareEgressTarget'):
                entry_code = remove_dead_blocks(body(source, entry))
                self.assertRegex(entry_code, r'UrnetworkDesktopSdkSession\.start\s*\([\s\S]*?'
                                             r'credentialVault\s*=\s*sessionCredentialVault\s*,')

        require_host_vault(host)
        for changed in (
            host.replace('by lazy { credentialVault ?: urnetworkCredentialVault(storageDirectory) }',
                         '= urnetworkCredentialVault(storageDirectory)'),
            host.replace('credentialVault = sessionCredentialVault', 'credentialVault = otherVault', 1),
            'credentialVault = otherVault'.join(host.rsplit('credentialVault = sessionCredentialVault', 1)),
            host.replace('UrnetworkDesktopSdkSession.start(', 'OtherSession.start(', 1),
            'OtherSession.start('.join(host.rsplit('UrnetworkDesktopSdkSession.start(', 1)),
        ):
            with self.assertRaises(AssertionError):
                require_host_vault(changed)
        self.assertIn('UrnetworkDesktopAuthBootstrapper(api, storageDirectory, appVersion, vault = credentialVault)', session)

    def test_urnetwork_release_paths_share_identity_and_do_not_persist_sessions(self):
        engine = DESKTOP + 'engines/urnetwork/'
        bootstrap = read(engine + 'UrnetworkDesktopAuthBootstrapper.kt')
        main = read(DESKTOP + 'Main.kt')
        relay = read(engine + 'UrnetworkRelayDeviceFactory.kt')
        start, end = body_span(bootstrap, 'saveRecord')
        durable = bootstrap[start:end]

        def require_contract(main_source, relay_source, durable_source):
            self.assertIn('UrnetworkDesktopHostAdapter(\n            DesktopPaths.current.urNetwork()', main_source)
            self.assertIn('UrnetworkRelayDeviceFactory(DesktopPaths.current.urNetwork()', main_source)
            self.assertIn('UrnetworkDesktopAuthBootstrapper(api, path, version).bootstrap()', relay_source)
            self.assertIn('listOf("identity", "signupAllowed", "clientId", "pendingRegistration")', durable_source)
            self.assertNotRegex(durable_source, r'"(?:byJwt|clientJwt|networkSpaceJson|instanceId|appVersion)"')

        require_contract(main, relay, durable)
        with self.assertRaises(AssertionError):
            require_contract(main.replace('UrnetworkRelayDeviceFactory(DesktopPaths.current.urNetwork()',
                                          'UrnetworkRelayDeviceFactory(otherPath'), relay, durable)
        with self.assertRaises(AssertionError):
            require_contract(main, relay, durable.replace('"identity",', '"clientJwt",'))

    def test_urnetwork_adapters_do_not_render_platform_cards(self):
        forbidden = r'(?<![\w.])(?:Scaffold|TopAppBar|UrnetworkLoadingContent|UrnetworkReadyContent|UrnetworkDisconnectedContent|UrnetworkLocationGroupState|Card|OutlinedCard|LazyColumn|Column|Row|Box|Canvas|UrnetworkLocationScreen|UrnetworkBalanceCard|UrnetworkSettingsCard)\s*(?=[({])'
        for path, function in (
            (ANDROID + 'settings/engines/UrnetworkEngineSettingsScreen.kt', 'UrnetworkEngineSettingsScreen'),
            (ANDROID + 'settings/engines/UrnetworkSharedTrafficScreen.kt', 'UrnetworkSharedTrafficContent'),
            (DESKTOP + 'settings/UrnetworkDesktopSettingsScreen.kt', 'UrnetworkDesktopSettingsScreen'),
            (DESKTOP + 'DesktopAppSettingsContent.kt', 'AppSettingsUrnetwork'),
        ):
            with self.subTest(function=function):
                code = body(read(path), function)
                if function in ("UrnetworkEngineSettingsScreen", "UrnetworkDesktopSettingsScreen"):
                    code = clean(read(path))
                self.assertNotRegex(code, forbidden)
                for fake in ('Card {}', 'LazyColumn {}', 'UrnetworkLocationScreen()', 'UrnetworkReadyContent()', 'Scaffold {}'):
                    with self.assertRaises(AssertionError):
                        self.assertNotRegex(code + fake, forbidden)

    def test_desktop_urnetwork_has_no_extra_consent_gate(self):
        paths = (
            'settings/UrnetworkDesktopSettingsScreen.kt',
            'settings/DesktopAutoModeSettingsScreen.kt',
            'DesktopAppConnectActions.kt',
            'DesktopAppEngineStarter.kt',
            'DesktopAppContent.kt',
            'DesktopAppSettingsContent.kt',
            'DesktopLinuxNativePolicyTargets.kt',
            'engines/urnetwork/UrnetworkDesktopConnection.kt',
            'engines/urnetwork/UrnetworkDesktopAuthBootstrapper.kt',
            'engines/urnetwork/UrnetworkDesktopHostAdapter.kt',
            'engines/urnetwork/UrnetworkDesktopSdkSession.kt',
        )
        forbidden = r'UrnetworkTermsDialog|UrnetworkAutoFallback|urNetworkTermsAccepted|termsAccepted|urnetwork_accept_terms|ur_direct_warning|ur_direct_title'
        for path in paths:
            with self.subTest(path=path):
                self.assertNotRegex(read(DESKTOP + path), forbidden)


class SharedScreenOwnership(unittest.TestCase):
    def test_whole_screen_adapters_render_once_at_root(self):
        for path, function, renderer, allowed in [
            (ANDROID + 'settings/engines/UrnetworkEngineSettingsScreen.kt', 'UrnetworkEngineSettingsScreen', 'UrnetworkSettingsScreen', ('BackHandler',)),
            (DESKTOP + 'settings/UrnetworkDesktopSettingsScreen.kt', 'UrnetworkDesktopSettingsScreen', 'UrnetworkSettingsScreen', ()),
            (SHARED + 'settings/engines/UrnetworkSettingsScreen.kt', 'UrnetworkSettingsScreen', 'Scaffold', ()),
            (ANDROID + 'servers/ServersScreen.kt', 'ServersScreen', 'ServersScreenContent', ('BackHandler',)),
            (ANDROID + 'servers/ServersScreen.kt', 'ServersScreenContent', 'SharedServersScreen', ('ServersLabels',)),
            (DESKTOP + 'settings/DesktopServersAdapter.kt', 'DesktopServers', 'SharedServersScreen', ('LaunchedEffect', 'ServersLabels')),
            (ANDROID + 'settings/engines/ByeDpiEngineSettingsScreen.kt', 'ByeDpiEngineSettingsScreen', 'SharedByeDpiSettingsScreen', ('BackHandler', 'ByeDpiScreenLabels')),
            (DESKTOP + 'ByeDpiDesktopSettingsScreen.kt', 'ByeDpiDesktopSettingsScreen', 'DesktopByeDpiSettingsEditor', ()),
            (DESKTOP + 'settings/DesktopByeDpiSettings.kt', 'DesktopByeDpiSettingsEditor', 'SharedByeDpiSettingsScreen', ()),
            (ANDROID + 'settings/SettingsScreen.kt', 'SettingsScreen', 'SettingsScreenContent', ('BackHandler',)),
            (ANDROID + 'settings/SettingsScreen.kt', 'SettingsScreenContent', 'SettingsScreenRenderer', ()),
            (DESKTOP + 'DesktopSettingsPage.kt', 'SettingsPage', 'SettingsScreenRenderer', ()),
            (SHARED + 'settings/SettingsScreenFrame.kt', 'SettingsScreenFrame', 'Scaffold', ()),
            (ANDROID + 'stats/TrafficStatsScreen.kt', 'TrafficStatsScreen', 'TrafficStatsScreenContent', ('LaunchedEffect',)),
            (ANDROID + 'stats/TrafficStatsScreen.kt', 'TrafficStatsScreenContent', 'SharedTrafficStatsScreen', ('BackHandler', 'TrafficStatsLabels')),
            (SHARED + 'stats/SharedTrafficStatsScreen.kt', 'SharedTrafficStatsScreen', 'Scaffold', ()),
            (DESKTOP + 'settings/DesktopTrafficStatsScreen.kt', 'DesktopTrafficStatsScreen', 'SharedTrafficStatsScreen', ('LaunchedEffect', 'TrafficStatsLabels')),
            (ANDROID + 'settings/engines/singbox/SingboxAdvancedSettingsScreen.kt', 'SingboxAdvancedSettingsScreen', 'SingboxAdvancedScreen', ('LaunchedEffect',)),
            (ANDROID + 'settings/engines/OperaEngineSettingsScreen.kt', 'OperaEngineSettingsScreen', 'OperaSettingsScreen', ('LaunchedEffect',)),
            (DESKTOP + 'settings/DesktopOperaSettingsScreen.kt', 'DesktopOperaSettingsScreen', 'OperaSettingsScreen', ('LaunchedEffect',)),
            (ANDROID + 'logs/LogsScreen.kt', 'LogsScreen', 'LogsScreenContent', ('BackHandler',)),
            (ANDROID + 'logs/LogsScreen.kt', 'LogsScreenContent', 'SharedLogsScreen', ()),
            (DESKTOP + 'DesktopLogsScreen.kt', 'DesktopLogsScreen', 'SharedLogsScreen', ('LaunchedEffect',)),
            (ANDROID + 'about/AboutScreen.kt', 'AboutScreen', 'SharedAboutScreen', ('BackHandler',)),
            (DESKTOP + 'settings/DesktopAboutScreen.kt', 'DesktopAboutScreen', 'SharedAboutScreen', ()),
            (ANDROID + 'backup/BackupScreen.kt', 'BackupScreen', 'SharedBackupScreen', ('OnboardingBackupDialogs',)),
            (DESKTOP + 'DesktopBackupScreen.kt', 'DesktopBackupScreen', 'SharedBackupScreen', ()),
            (ANDROID + 'settings/LanguageScreen.kt', 'LanguageScreenContent', 'SharedLanguageScreen', ()),
            (DESKTOP + 'settings/DesktopLanguageScreen.kt', 'DesktopLanguageScreen', 'SharedLanguageScreen', ()),
            (ANDROID + 'settings/AutoModeSettingsScreen.kt', 'AutoModeSettingsScreen', 'SharedAutoModeScreen', ('BackHandler',)),
            (DESKTOP + 'settings/DesktopAutoModeSettingsScreen.kt', 'DesktopAutoModeSettingsScreen', 'SharedAutoModeScreen', ()),
        ]:
            with self.subTest(function=function):
                self.require_adapter_renderer(path, function, renderer, allowed)

    def require_adapter_renderer(self, path, function, renderer, allowed):
        source = read(path)
        require_root_renderer(source, function, renderer, allowed)
        code = body(source, function)
        start, _ = body_span(source, function)
        match = re.search(r'(?<![\w.@])' + re.escape(renderer) + r'\s*(?=[({])', code)
        self.assertIsNotNone(match, f'{function}: renderer not found')
        position = start + match.start()
        end = position + len(renderer)
        for replacement in (
            'LocalContractRenderer',
            '/* ' + renderer + '() */ LocalContractRenderer',
            'if (false) { ' + renderer + '() }; LocalContractRenderer',
            renderer + '(); LocalContractRenderer',
        ):
            with self.subTest(mutation=replacement):
                changed = source[:position] + replacement + source[end:]
                with self.assertRaises(AssertionError):
                    require_root_renderer(changed, function, renderer, allowed)

    def test_stats_ownership_rejects_slots_and_platform_layout(self):
        def check_signature(source):
            start, _ = body_span(source, 'SharedTrafficStatsScreen')
            signature = clean(source)[:start].split('SharedTrafficStatsScreen(')[-1]
            self.assertNotIn('@Composable', signature)

        shared = read(SHARED + 'stats/SharedTrafficStatsScreen.kt')
        check_signature(shared)
        with self.assertRaises(AssertionError):
            check_signature(shared.replace('SharedTrafficStatsScreen(', 'SharedTrafficStatsScreen(notices: @Composable () -> Unit,'))
        for renderer in ('TopAppBar', 'SnackbarHost', 'TrafficStatsList', 'StatsSummary', 'TrafficSessionsHeader'):
            require_call(shared, 'SharedTrafficStatsScreen', renderer, nested=True)
            require_call_mutations(shared, 'SharedTrafficStatsScreen', renderer, nested=True)
        for path, function in ((ANDROID + 'stats/TrafficStatsScreen.kt', 'TrafficStatsScreenContent'),
                               (DESKTOP + 'settings/DesktopTrafficStatsScreen.kt', 'DesktopTrafficStatsScreen')):
            source = read(path)
            check = r'(?<![\w.])(?:Scaffold|TopAppBar|Card|Column|Row|Box|LazyColumn|Text|Icon|SnackbarHost)\s*(?=[({])'
            self.assertNotRegex(body(source, function), check)
            start, _ = body_span(source, function)
            changed = source[:start] + '\nCard {}\n' + source[start:]
            with self.assertRaises(AssertionError):
                self.assertNotRegex(body(changed, function), check)

    def test_logs_ownership_rejects_slots_and_platform_layout(self):
        shared = read(SHARED + 'logs/SharedLogsScreen.kt')
        android = read(ANDROID + 'logs/LogsScreen.kt')
        desktop = read(DESKTOP + 'DesktopLogsScreen.kt')
        require_logs_ownership(shared, android, desktop)
        signature = '    feedback: String? = null,\n'
        self.assertIn(signature, shared)
        with self.assertRaises(AssertionError):
            require_logs_ownership(shared.replace(signature, signature + '    header: @Composable () -> Unit,\n'),
                                   android, desktop)
        for source, function, other in ((android, 'LogsScreenContent', desktop),
                                        (desktop, 'DesktopLogsScreen', android)):
            start, _ = body_span(source, function)
            changed = source[:start] + '\nColumn {}\n' + source[start:]
            with self.assertRaises(AssertionError):
                if function == 'LogsScreenContent':
                    require_logs_ownership(shared, changed, other)
                else:
                    require_logs_ownership(shared, other, changed)

    def test_auto_priority_is_owned_by_the_shared_screen_without_platform_slots(self):
        source = read(SHARED + 'settings/SharedAutoModeScreen.kt')
        for callee in ('SharedLeafScreen', 'AutoModeWarning', 'AutoPriorityRows', 'SnackbarHost'):
            nested = callee != 'SharedLeafScreen'
            require_call(source, 'SharedAutoModeScreen', callee, nested=nested)
            require_call_mutations(source, 'SharedAutoModeScreen', callee, nested=nested)

        def require_data_only(screen):
            start, _ = body_span(screen, 'SharedAutoModeScreen')
            signature = clean(screen)[:start].split('SharedAutoModeScreen(')[-1]
            self.assertNotIn('@Composable', signature)

        require_data_only(source)
        for slot in ('before', 'after', 'footer'):
            changed = source.replace('SharedAutoModeScreen(',
                                     f'SharedAutoModeScreen({slot}: @Composable () -> Unit, ', 1)
            with self.assertRaises(AssertionError):
                require_data_only(changed)

    def test_shared_ownership_and_both_builds(self):
        owners = shared_owners()
        sources = {
            source.relative_to(ROOT).as_posix(): source.read_text(encoding='utf-8')
            for platform in ('app/src/main/', 'desktop/src/main/', 'shared-ui/src/main/')
            for source in (ROOT / platform).rglob('*.kt')
        }
        owners = {symbol: SHARED + path for symbol, path in owners.items()}
        owners['RoutingPolicyScreen'] = ROUTING_OWNER
        for symbol, owner in owners.items():
            with self.subTest(symbol=symbol):
                require_shared_renderer(sources, symbol, owner)
                for platform in (ANDROID, DESKTOP, SHARED):
                    duplicate = dict(sources)
                    duplicate[platform + 'ContractDuplicate.kt'] = '@Composable fun ' + symbol + '() {}'
                    with self.assertRaises(AssertionError):
                        require_owner(duplicate, symbol, owner)
        urnetwork = read(SHARED + 'settings/engines/UrnetworkSettingsScreen.kt')
        for callee in ('TopAppBar', 'UrnetworkLoadingContent', 'UrnetworkDisconnectedContent', 'UrnetworkReadyContent'):
            require_call(urnetwork, 'UrnetworkSettingsScreen', callee, nested=True)
            require_call_mutations(urnetwork, 'UrnetworkSettingsScreen', callee, nested=True)
        frame = read(SHARED + 'settings/SettingsScreenFrame.kt')
        require_settings_renderer(frame)
        for callee in ('Scaffold', 'TopAppBar', 'CircularProgressIndicator'):
            require_call(frame, 'SettingsScreenFrame', callee, nested=True)
            require_call_mutations(frame, 'SettingsScreenFrame', callee, nested=True)
        for section in ('SettingsConnectionContent', 'EngineSettingsList', 'SettingsNetworkContent',
                        'SettingsSecurityContent', 'SettingsOverviewLinksContent'):
            source = read(SHARED + 'settings/SettingsOverviewContent.kt')
            require_call(source, 'SettingsOverviewContent', section, nested=True)
            require_call_mutations(source, 'SettingsOverviewContent', section, nested=True)
        require_root_renderer(read(SHARED + 'settings/SettingsOverviewContent.kt'), 'SettingsOverviewContent', 'LazyColumn')
        require_call(read(SHARED + 'settings/engines/OperaSettingsContent.kt'), 'OperaSettingsScreen', 'OperaSettingsContent', nested=True)
        require_call(read(SHARED + 'backup/BackupScreenContent.kt'), 'SharedBackupScreen', 'BackupScreenContent', nested=True)
        require_call(read(SHARED + 'about/AboutContent.kt'), 'SharedAboutScreen', 'AboutContent', nested=True)
        for caller, targets in (
            ('FptnSharedScreen', ('FptnSettingsContent', 'FptnSniContent')),
            ('FptnSettingsContent', ('FptnTokenCard', 'FptnBypassCard', 'FptnServersCard')),
        ):
            source = read(SHARED + 'settings/engines/' + caller + '.kt')
            for target in targets:
                require_call(source, caller, target, nested=True)
                require_call_mutations(source, caller, target, nested=True)
        opera = read(SHARED + 'settings/engines/OperaSettingsContent.kt')
        regions = body(opera, 'OperaSettingsContent').split('HorizontalDivider()', 1)[1].split('labels.selection', 1)[0]
        self.assertRegex(regions, r'\bRow\s*\([^{}]*\)\s*\{\s*labels\.regions\.forEach')
        for callee in ('WarpScreenContent', 'WarpProfileListContent', 'WarpActionRow'):
            source = read(SHARED + 'settings/engines/WarpProfileScreen.kt')
            require_call(source, 'WarpProfileScreen', callee, nested=True)
            require_call_mutations(source, 'WarpProfileScreen', callee, nested=True)
        for build in ('app/build.gradle.kts', 'desktop/build.gradle.kts'):
            self.assertIn('../shared-ui/src/main/kotlin', read(build))

    def test_warp_profiles_and_selector_have_one_shared_owner(self):
        for caller, callees in (
                ('WarpMasqueSettingsContent', ('WarpProfileScreen', 'MasqueScreenContent')),
                ('WarpProfileScreen', ('WarpEditScreen', 'WarpInfoDialog', 'WarpTransportHeader')),
                ('MasqueScreenContent', ('WarpTransportHeader', 'MasqueSettingsContent')),
                ('WarpTransportHeader', ('WarpMasqueTransportSelector',)),
                ('WarpMasqueTransportSelector', ('ByeDpiModeSelector',)),
                ('Content', ('ByeDpiModeSelector',))):
            file = 'WarpMasqueSettingsContent' if caller == 'WarpTransportHeader' else caller
            if caller == 'Content':
                file = 'SharedByeDpiSettingsScreen'
            source = read(SHARED + 'settings/engines/' + file + '.kt')
            for callee in callees:
                require_call(source, caller, callee, nested=True)
                require_call_mutations(source, caller, callee, nested=True)
            if caller != 'Content':
                self.assertNotRegex(clean(source), r'@Composable\s*\(')
        selector = read(SHARED + 'settings/engines/WarpMasqueTransportSelector.kt')
        self.assertNotRegex(clean(selector), r'\b(?:SegmentedButton|SingleChoiceSegmentedButtonRow)\s*\(')
        for path, caller in (
                (ANDROID + 'settings/engines/WarpMasqueSettingsScreen.kt', 'WarpMasqueSettingsScreen'),
                (DESKTOP + 'DesktopWarpTransportSettings.kt', 'AppSettingsWarpTransports')):
            source = read(path)
            def require_shared_route(text):
                require_call(text, caller, 'WarpMasqueSettingsContent')
                self.assertNotRegex(clean(text), r'\bfun\s+WarpMasqueSettingsContent\s*\(')
                self.assertNotRegex(body(text, caller), r'\b(?:Column|Scaffold|Text|Button|WarpProfileScreen|MasqueScreenContent)\s*[(\{]')
            require_shared_route(source)
            with self.assertRaises(AssertionError):
                require_shared_route(source + '\n@Composable fun WarpMasqueSettingsContent() {}')
            with self.assertRaises(AssertionError):
                require_shared_route(source.replace('WarpMasqueSettingsContent(', 'Column {}; WarpMasqueSettingsContent('))

    def test_warp_editor_is_shared(self):
        desktop = read(DESKTOP + 'settings/WarpProfileSettingsScreen.kt')
        shared = read(SHARED + 'settings/engines/WarpEditScreen.kt')
        self.assertNotRegex(clean(desktop), r'\bfun\s+WarpCyberportalConsentDialog\s*\(')
        self.assertNotRegex(clean(desktop), r'\bfun\s+WarpProfileDialogContent\s*\(')
        for callee in ('Scaffold', 'TopAppBar', 'WarpEditorFields', 'WarpDoHSection'):
            require_call(shared, 'WarpEditScreen', callee, nested=True)
            require_call_mutations(shared, 'WarpEditScreen', callee, nested=True)
        for platform in (ANDROID, DESKTOP):
            for source in (ROOT / platform).rglob('*.kt'):
                code = clean(source.read_text(encoding='utf-8'))
                self.assertNotRegex(code, r'\bfun\s+WarpEditScreen\s*\(')
                self.assertNotRegex(code, r'(?<![\w.])WarpEditorFields\s*\(')


class SharedSingboxAndSettingsRoutes(unittest.TestCase):
    def test_singbox_main_branch(self):
        android = read(ANDROID + 'settings/engines/singbox/SingboxEngineSettingsScreen.kt')
        desktop = read(DESKTOP + 'settings/SingboxProfileSettingsScreen.kt')
        adapter = read(DESKTOP + 'settings/DesktopSingboxMainAdapter.kt')
        shared = read(SHARED + 'settings/engines/SingboxMainScreen.kt')
        sections = read(SHARED + 'settings/engines/SingboxMainSections.kt')
        for source, function, callee in (
            (shared, 'SingboxMainScreen', 'SingboxMainChain'),
            (sections, 'SingboxMainChain', 'SingboxChainAddDialog'),
        ):
            require_call(source, function, callee, nested=True)
            require_call_mutations(source, function, callee, nested=True)
        picker = body(sections, 'SingboxChainAddDialog')
        for pattern in (
            r'\bAlertDialog\s*\(',
            r'\btext\s*=\s*\{\s*LazyColumn\s*\(\s*modifier\s*=\s*Modifier\.heightIn\(max\s*=\s*360\.dp\)\s*\)',
            r'\bitems\s*\(\s*state\.chainAddable\s*,\s*key\s*=\s*\{\s*it\.id\s*\}\s*\)',
            r'\bactions\.chainAdd\s*\(\s*entry\.id\s*\)',
        ):
            self.assertRegex(picker, pattern)
        self.assertNotRegex(clean(shared), r'\b(?:extraContent|extraTopActions)\b')
        for source, function, renderer, allowed in (
            (android, 'SingboxEngineSettingsScreen', 'SingboxMainScreen', ()),
            (desktop, 'SingboxProfileSettingsScreen', 'DesktopSingboxMain',
             ('DesktopSingboxMainInputs', 'DesktopSingboxMainActions')),
            (adapter, 'DesktopSingboxMain', 'SingboxMainScreen', ('LaunchedEffect',)),
        ):
            with self.subTest(function=function):
                require_call(source, function, renderer)
                require_call_mutations(source, function, renderer)
                require_root_renderer(source, function, renderer, allowed)
                require_singbox_adapter_layout(source, function)
                code = body(source, function)
                start, _ = body_span(source, function)
                match = re.search(r'(?<![\w.@])' + re.escape(renderer) + r'\s*(?=[({])', code)
                position = start + match.start()
                for replacement in (
                    'if (false) ' + renderer + '(); LocalContractRenderer',
                    renderer + '(); if (condition) Column {}',
                    renderer + '(); if (condition) { Column {} }',
                ):
                    changed = source[:position] + replacement + source[position + len(renderer):]
                    with self.assertRaises(AssertionError):
                        require_root_renderer(changed, function, renderer, allowed)
                        require_singbox_adapter_layout(changed, function)
        with self.assertRaises(AssertionError):
            require_singbox_adapter_layout(
                adapter.replace('extraDialogs = extraDialogs,', 'extraDialogs = {},', 1),
                'DesktopSingboxMain',
            )
        for replacement in ('Column {}', 'if (enabled) { Column {} }'):
            changed = desktop.replace('DesktopSingboxMain(', replacement + '\n    DesktopSingboxMain(', 1)
            with self.assertRaises(AssertionError):
                require_singbox_adapter_layout(changed, 'SingboxProfileSettingsScreen')
        for anchor in ("DesktopSingboxDialogs(dialogs, inputs, actions)",
                       "DesktopSingboxProfileDialog(dialogs, inputs, actions)",
                       "DesktopSingboxStatusDialog(dialogs, inputs)",
                       "if (editor.showDialog) {", "editor.pendingRemoveId?.let { id ->"):
            changed = desktop.replace(anchor, 'Column {}\n    ' + anchor, 1)
            self.assertNotEqual(changed, desktop)
            with self.assertRaises(AssertionError):
                require_singbox_adapter_layout(changed, 'SingboxProfileSettingsScreen')
        anchor = 'DesktopSingboxDialogs(dialogs, inputs, actions)'
        self.assertEqual(desktop.count(anchor), 2)
        for occurrence in range(2):
            position = desktop.find(anchor) if occurrence == 0 else desktop.rfind(anchor)
            changed = desktop[:position] + 'extraPlatformContent()\n    ' + desktop[position:]
            changed += '\n@Composable fun extraPlatformContent() { Column {} }\n'
            with self.subTest(occurrence=occurrence), self.assertRaises(AssertionError):
                require_singbox_adapter_layout(changed, 'SingboxProfileSettingsScreen')
        for caller, callee in (
            ('SingboxMainScreen', 'SingboxSettingsContent'),
            ('SingboxMainScreen', 'SingboxMainGroupItem'),
            ('SingboxMainScreen', 'SingboxMainProfileItem'),
            ('SingboxMainGroupItem', 'SingboxSubscriptionHeader'),
            ('SingboxMainProfileItem', 'SingboxProfileSelectionRow'),
        ):
            with self.subTest(caller=caller, callee=callee):
                require_call(shared, caller, callee, nested=True)
                require_call_mutations(shared, caller, callee, nested=True)

    def test_singbox_advanced_route_rejects_lost_or_reordered_arguments(self):
        source = read(DESKTOP + 'DesktopAppSettingsContent.kt')
        args = ['modifier', 'singboxAdvanced', 'onSingboxAdvancedBack', 'onSingboxBack', 'onSingboxAdvancedOpen']
        original = 'AppSettingsSingbox(' + ', '.join(args) + ')'
        self.assertIn(original, source)
        self.require_singbox_advanced_route(source)
        for index in range(1, len(args)):
            mutated = args[:index] + args[index + 1:]
            with self.subTest(missing=args[index]), self.assertRaises(AssertionError):
                self.require_singbox_advanced_route(source.replace(original, 'AppSettingsSingbox(' + ', '.join(mutated) + ')', 1))
        for index in range(1, len(args) - 1):
            mutated = args.copy()
            mutated[index], mutated[index + 1] = mutated[index + 1], mutated[index]
            with self.subTest(swapped=index), self.assertRaises(AssertionError):
                self.require_singbox_advanced_route(source.replace(original, 'AppSettingsSingbox(' + ', '.join(mutated) + ')', 1))
        for assignment in ('advanced = advanced,', 'onAdvancedBack = onAdvancedBack,',
                           'onBack = onBack,', 'onOpenAdvanced = onAdvancedOpen,'):
            self.assertIn(assignment, source)
            with self.subTest(assignment=assignment), self.assertRaises(AssertionError):
                self.require_singbox_advanced_route(source.replace(assignment, '', 1))

    def test_singbox_advanced_branch(self):
        self.require_singbox_advanced_route(read(DESKTOP + 'DesktopAppSettingsContent.kt'))
        self.require_singbox_advanced(read(DESKTOP + 'settings/SingboxProfileSettingsScreen.kt'))

    def require_singbox_advanced_route(self, source):
        nav = body(source, 'AppSettings')
        self.assertRegex(nav, r'AppSettingsSingbox\s*\(\s*modifier\s*,\s*singboxAdvanced\s*,\s*onSingboxAdvancedBack\s*,\s*onSingboxBack\s*,\s*onSingboxAdvancedOpen\s*\)')
        adapter = body(source, 'AppSettingsSingbox')
        self.assertRegex(adapter, r'SingboxProfileSettingsScreen\s*\([\s\S]*?advanced\s*=\s*advanced\s*,')
        for assignment in ('onAdvancedBack = onAdvancedBack,', 'onBack = onBack,', 'onOpenAdvanced = onAdvancedOpen,'):
            self.assertIn(assignment, adapter)

    def require_singbox_advanced(self, source):
        code = body(source, 'SingboxProfileSettingsScreen')
        match = re.search(r'if\s*\(\s*advanced\s*\)\s*\{', code)
        self.assertIsNotNone(match)
        start = match.end()
        depth = 1
        end = start
        while end < len(code) and depth:
            depth += (code[end] == '{') - (code[end] == '}')
            end += 1
        self.assertEqual(depth, 0)
        branch = code[start:end - 1]
        require_root_renderer('fun Advanced() {' + branch + '}', 'Advanced', 'SingboxAdvancedScreen')
        self.assertRegex(branch, r'\breturn\s*$')

    def test_theme_entrypoints(self):
        android = body(read('app/src/main/java/ru/ozero/app/MainActivity.kt'), 'onCreate')
        self.assertRegex(android, r'\bOzeroTheme\s*\{')
        require_call(read(DESKTOP + 'DesktopAppContent.kt'), 'DesktopAppContent', 'OzeroDesktopTheme')
        require_call(read(DESKTOP + 'OzeroDesktopTheme.kt'), 'OzeroDesktopTheme', 'OzeroTheme', nested=True)
        self.assertRegex(clean(read(SHARED + 'theme/Theme.kt')), r'\bfun\s+OzeroTheme\s*\(')

    def test_route_inventory_is_explicit(self):
        # New destinations require an intentional contract review. Existing
        # unguarded destinations are legacy coverage gaps, not exemptions.
        android = clean(read(ANDROID + 'TopScreen.kt'))
        enum_body = re.search(r'enum\s+class\s+TopScreen\s*\{([^}]*)}', android).group(1)
        self.assertEqual(set(re.findall(r'\b[A-Za-z][A-Za-z0-9]*\b', enum_body)), set(
            'Main Settings SplitTunnel Servers About Logs ByeDpiEngineSettings UrnetworkEngineSettings '
            'WarpEngineSettings MasqueSettings StrategyTest StatsHistory Backup AutoModeSettings Language '
            'UrnetworkSharedTraffic FptnSettings SingboxSettings SingboxAdvancedSettings OperaSettings GfVpnSettings'.split()))
        desktop = clean(read(DESKTOP + 'DesktopNavigation.kt'))
        enum_body = re.search(r'enum\s+class\s+SettingsDestination\s*\([^)]*\)\s*\{([^}]*)}', desktop).group(1)
        self.assertEqual(set(re.findall(r'\b([A-Za-z][A-Za-z0-9]*)\s*\(', enum_body)), set(
            'AutoMode ByeDpi Dns Fptn GfVpn Masque Opera Urnetwork Warp Singbox Servers Language Logs TrafficStats Backup About'.split()))
        require_route(read(DESKTOP + 'DesktopAppContent.kt'), 'DesktopHomeSessionContent',
                      r'DesktopTab\.Settings', 'AppSettings')

    def test_settings_and_language_reject_platform_content_slots(self):
        def require_data_only(source, function):
            code = clean(source)
            opening, _ = body_span(code, function)
            signature = code[code.index('fun ' + function + '('):opening]
            if '@Composable' in signature:
                raise AssertionError(f'{function} accepts platform markup')

        for path, function in (
            ('SettingsScreenFrame.kt', 'SettingsScreenRenderer'),
            ('SettingsOverviewContent.kt', 'SettingsOverviewContent'),
            ('SettingsNetworkSecurityContent.kt', 'SettingsSecurityContent'),
            ('LanguageScreenContent.kt', 'SharedLanguageScreen'),
            ('LanguageList.kt', 'LanguageList'),
        ):
            source = read(SHARED + 'settings/' + path)
            require_data_only(source, function)
            start = 'fun ' + function + '('
            mutated = source.replace(start, start + 'extra: @Composable () -> Unit, ', 1)
            with self.subTest(function=function), self.assertRaises(AssertionError):
                require_data_only(mutated, function)
        for path, function, callee in (
            ('SettingsNetworkSecurityContent.kt', 'SettingsSecurityContent', 'AlwaysOnVpnBanner'),
            ('LanguageScreenContent.kt', 'SharedLanguageScreen', 'LanguageList'),
            ('LanguageList.kt', 'LanguageList', 'SettingsError'),
            ('LanguageList.kt', 'LanguageList', 'LanguageRow'),
        ):
            source = read(SHARED + 'settings/' + path)
            require_call(source, function, callee, nested=True)
            require_call_mutations(source, function, callee, nested=True)

    def test_settings_renderer_negative_fixtures(self):
        source = ("fun SettingsScreenRenderer() { SettingsScreenFrame() { padding -> "
                  "if (model != null) { SettingsOverviewContent() } } }")
        require_settings_renderer(source)
        for changed in (
            source.replace('SettingsScreenFrame()', 'LocalFrame()'),
            source.replace('SettingsOverviewContent()', 'LocalOverview()'),
            source.replace('SettingsOverviewContent()', 'SettingsOverviewContent(); SettingsOverviewContent()'),
            source.replace('SettingsOverviewContent()', 'if (false) { SettingsOverviewContent() }; LocalOverview()'),
            source.replace('SettingsScreenFrame() {', 'SettingsOverviewContent(); SettingsScreenFrame() {'),
            source.replace('SettingsOverviewContent()', 'SettingsOverviewContent(); Column {}'),
        ):
            with self.subTest(changed=changed), self.assertRaises(AssertionError):
                require_settings_renderer(changed)
        real = read(SHARED + 'settings/SettingsScreenFrame.kt')
        start, _ = body_span(real, 'SettingsScreenRenderer')
        for target in ('SettingsScreenFrame', 'SettingsOverviewContent'):
            position = real.index(target + '(', start)
            end = position + len(target)
            for replacement in ('LocalRenderer', target + '(); ' + target, 'Column {}; ' + target):
                with self.subTest(target=target, replacement=replacement), self.assertRaises(AssertionError):
                    require_settings_renderer(real[:position] + replacement + real[end:])
        for platform in (ANDROID, DESKTOP, SHARED):
            sources = {SHARED + 'settings/SettingsScreenFrame.kt':
                       'fun SettingsScreenRenderer() {}\nfun SettingsScreenFrame() {}'}
            sources[platform + 'Duplicate.kt'] = 'fun SettingsScreenRenderer() {}'
            with self.assertRaises(AssertionError):
                require_owner(sources, 'SettingsScreenRenderer', SHARED + 'settings/SettingsScreenFrame.kt')

    def test_negative_fixtures(self):
        for dead in ('if (false) SharedAboutScreen()', 'if (false)\n SharedAboutScreen()',
                     'if (false) { SharedAboutScreen() }'):
            with self.assertRaises(AssertionError):
                require_call('fun Adapter() { ' + dead + '; LocalScreen() }', 'Adapter', 'SharedAboutScreen')
        with self.assertRaises(AssertionError):
            require_root_renderer('fun Adapter() { if (false) SharedAboutScreen() }', 'Adapter', 'SharedAboutScreen')
        repeated = 'fun Before() { SharedAboutScreen() }\nfun Adapter() { SharedAboutScreen() }'
        require_call_mutations(repeated, 'Adapter', 'SharedAboutScreen')
        for replacement in ('Column {}', 'if (enabled) Column {}', 'if (enabled) { Column {} }'):
            with self.assertRaises(AssertionError):
                require_singbox_adapter_layout('fun Adapter() { SingboxMainScreen(); ' + replacement + ' }', 'Adapter')
        for slot in ('extraContent', 'extraTopActions'):
            with self.assertRaises(AssertionError):
                require_singbox_adapter_layout('fun Adapter() { SingboxMainScreen(' + slot + ' = {}) }', 'Adapter')
        overview = 'fun Adapter() { SettingsOverviewContent() }'
        require_root_renderer(overview, 'Adapter', 'SettingsOverviewContent')
        for changed in (overview.replace('SettingsOverviewContent()', 'LocalOverview()'),
                        overview.replace('SettingsOverviewContent()', 'SettingsOverviewContent(); LocalOverview()')):
            with self.assertRaises(AssertionError):
                require_root_renderer(changed, 'Adapter', 'SettingsOverviewContent')
        traffic = 'fun Adapter() { SharedTrafficStatsScreen() }'
        require_root_renderer(traffic, 'Adapter', 'SharedTrafficStatsScreen')
        for changed in (traffic.replace('SharedTrafficStatsScreen()', 'LocalTraffic()'),
                        traffic.replace('SharedTrafficStatsScreen()', 'SharedTrafficStatsScreen(); LocalTraffic()')):
            with self.assertRaises(AssertionError):
                require_root_renderer(changed, 'Adapter', 'SharedTrafficStatsScreen')
        advanced = 'fun SingboxProfileSettingsScreen() { if (advanced) { SingboxAdvancedScreen(); return } }'
        self.require_singbox_advanced(advanced)
        for changed in (advanced.replace('SingboxAdvancedScreen()', 'LocalScreen()'),
                        advanced.replace('SingboxAdvancedScreen()', 'SingboxAdvancedScreen(); LocalScreen()')):
            with self.assertRaises(AssertionError):
                self.require_singbox_advanced(changed)
        nav = 'fun Routes() { when (route) { TopScreen.Logs -> LogsScreen() } }'
        require_route(nav, 'Routes', r'TopScreen\.Logs', 'LogsScreen')
        for changed in (nav.replace('LogsScreen()', 'PlatformLogs()'),
                        nav.replace('LogsScreen()', 'PlatformLogs() /* LogsScreen() */')):
            with self.assertRaises(AssertionError):
                require_route(changed, 'Routes', r'TopScreen\.Logs', 'LogsScreen')
        byedpi = 'fun Routes() { when (route) { TopScreen.ByeDpiEngineSettings -> ByeDpiEngineSettingsScreen() } }'
        require_route(byedpi, 'Routes', r'TopScreen\.ByeDpiEngineSettings', 'ByeDpiEngineSettingsScreen')
        with self.assertRaises(AssertionError):
            require_route(byedpi.replace('ByeDpiEngineSettingsScreen()', 'LocalByeDpi()'), 'Routes', r'TopScreen\.ByeDpiEngineSettings', 'ByeDpiEngineSettingsScreen')
        for changed in ('fun Adapter() { LocalByeDpi() }',
                        'fun Adapter() { if (false) { SharedByeDpiSettingsScreen() }; LocalByeDpi() }',
                        'fun Adapter() { SharedByeDpiSettingsScreen(); LocalByeDpi() }'):
            with self.assertRaises(AssertionError):
                require_root_renderer(changed, 'Adapter', 'SharedByeDpiSettingsScreen')
        opera = 'fun Routes() { when (route) { TopScreen.OperaSettings -> OperaEngineSettingsScreen() } }'
        require_route(opera, 'Routes', r'TopScreen\.OperaSettings', 'OperaEngineSettingsScreen')
        with self.assertRaises(AssertionError):
            require_route(opera.replace('OperaEngineSettingsScreen()', 'LocalOpera()'), 'Routes', r'TopScreen\.OperaSettings', 'OperaEngineSettingsScreen')
        desktop = 'fun Settings() { when (settingsDestination) { SettingsDestination.About -> DesktopAboutScreen() } }'
        require_route(desktop, 'Settings', r'SettingsDestination\.About', 'DesktopAboutScreen')
        with self.assertRaises(AssertionError):
            require_route(desktop.replace('DesktopAboutScreen()', 'RenamedLocalAbout()'), 'Settings',
                          r'SettingsDestination\.About', 'DesktopAboutScreen')
        for shared in ('SharedAboutScreen', 'SharedBackupScreen'):
            with self.assertRaises(AssertionError):
                require_call('fun Adapter() { RenamedLocalRenderer() }', 'Adapter', shared)
        require_root_renderer('fun Adapter() { SharedAboutScreen() }', 'Adapter', 'SharedAboutScreen')
        annotated = 'fun Adapter() { val actions: @Composable () -> Unit = {}; SharedAboutScreen() }'
        require_root_renderer(annotated, 'Adapter', 'SharedAboutScreen')
        with self.assertRaises(AssertionError):
            require_root_renderer(annotated.replace('SharedAboutScreen()', 'LocalScreen()'), 'Adapter', 'SharedAboutScreen')
        for changed in ('fun Adapter() { if (false) { SharedAboutScreen() }; LocalScreen() }',
                        'fun Adapter() { SharedAboutScreen(); LocalScreen() }'):
            with self.assertRaises(AssertionError):
                require_root_renderer(changed, 'Adapter', 'SharedAboutScreen')
        for renderer in ('LogsScreenContent', 'SharedLogsScreen'):
            for changed in (f'fun Adapter() {{ RenamedLocalLogs() }}',
                            f'fun Adapter() {{ if (false) {{ {renderer}() }}; RenamedLocalLogs() }}',
                            f'fun Adapter() {{ {renderer}(); RenamedLocalLogs() }}'):
                with self.assertRaises(AssertionError):
                    require_root_renderer(changed, 'Adapter', renderer)
        adapter = 'fun Adapter() { SharedLogsScreen() }'
        with self.assertRaises(AssertionError):
            require_call(adapter.replace('SharedLogsScreen()', 'RenamedPlatformRenderer()'), 'Adapter', 'SharedLogsScreen')


if __name__ == '__main__':
    unittest.main()

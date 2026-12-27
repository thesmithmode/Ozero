"""Source contract for production routes; runtime rendering needs UI tests too."""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
ANDROID = 'app/src/main/java/ru/ozero/app/ui/'
DESKTOP = 'desktop/src/main/kotlin/ru/ozero/desktop/'
SHARED = 'shared-ui/src/main/kotlin/ru/ozero/app/ui/'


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


def require_call(source, function, callee):
    code = remove_dead_blocks(body(source, function))
    if not re.search(r'(?<![\w.])' + re.escape(callee) + r'\s*(?=[({])', code):
        raise AssertionError(f'{function} must call {callee}')


def require_call_mutations(source, function, callee):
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
            require_call(changed, function, callee)
        except AssertionError:
            continue
        raise AssertionError(f'{function}: {callee} mutation was accepted')


def require_root_renderer(source, function, renderer, allowed=()):
    """Require one unconditional root renderer and reject extra root UI calls."""
    code = body(source, function)
    braces = parens = 0
    calls = []
    for match in re.finditer(r'[{}()]|(?<![\w.@])([A-Z][A-Za-z0-9_]*)\s*(?=[({])', code):
        token = match.group()
        if match.group(1):
            if braces == 0 and parens == 0:
                prefix = code[:match.start()]
                if re.search(r'\bif\s*\([^{};]*\)\s*$', prefix):
                    raise AssertionError(f'{function}: conditional root renderer')
                calls.append(match.group(1))
        elif token == '{':
            braces += 1
        elif token == '}':
            braces -= 1
        elif token == '(':
            parens += 1
        elif token == ')':
            parens -= 1
    if calls.count(renderer) != 1 or set(calls) - {renderer, *allowed}:
        raise AssertionError(f'{function}: unexpected root renderers {calls}')


def require_singbox_adapter_layout(source, function):
    """Reject platform screen layouts, allowing only desktop dialogs."""
    code = remove_dead_blocks(body(source, function))
    chars = list(code)
    if re.search(r'\b(?:extraContent|extraTopActions)\b', code):
        raise AssertionError(f'{function}: obsolete inline screen extension')
    if function == 'SingboxProfileSettingsScreen':
        call = re.search(r'(?<![\w.])DesktopSingboxMain\s*\(', code)
        if call is None:
            raise AssertionError('missing shared screen')
        depth, end = 1, call.end()
        while end < len(code) and depth:
            depth += (code[end] == '(') - (code[end] == ')')
            end += 1
        if depth:
            raise AssertionError('unbalanced shared screen call')
        for slot in ('extraDialogs',):
            match = re.search(r'\b' + slot + r'\s*=\s*\{', code[call.end():end])
            if match is None:
                raise AssertionError(f'missing desktop {slot} slot')
            start = call.end() + match.start()
            pos = call.end() + match.end()
            nesting = 1
            while pos < end and nesting:
                nesting += (code[pos] == '{') - (code[pos] == '}')
                pos += 1
            if nesting:
                raise AssertionError(f'unbalanced {slot} slot')
            for index in range(start, pos):
                if chars[index] != '\n':
                    chars[index] = ' '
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


def require_route(source, function, route, callee):
    pattern = route + r'\s*->\s*(?:[\w.]+\.)?' + re.escape(callee) + r'\s*\('
    if not re.search(pattern, body(source, function)):
        raise AssertionError(f'{function}: route must render {callee}')


def require_owner(sources, symbol, expected):
    declaration = (r'\bfun\s+(?:<(?:[^<>]|<[^<>]*>)*>\s*)?'
                   r'(?:[\w.]+\.)?' + re.escape(symbol) + r'\s*\(')
    owners = [path for path, source in sources.items()
              for _ in re.finditer(declaration, clean(source))]
    if owners != [expected]:
        raise AssertionError(f'{symbol}: owners {owners}, expected {expected}')


def read(path):
    return (ROOT / path).read_text(encoding='utf-8')


class SharedRoutes(unittest.TestCase):
    def test_android_routes_and_adapters(self):
        nav = read(ANDROID + 'RootNavigationScreens.kt')
        for route, screen in [('Settings', 'SettingsScreen'), ('Logs', 'LogsScreen'), ('Backup', 'BackupScreen'),
                              ('WarpEngineSettings', 'WarpMasqueSettingsScreen'),
                              ('MasqueSettings', 'WarpMasqueSettingsScreen'), ('Language', 'LanguageScreen'),
                              ('About', 'AboutScreen'), ('FptnSettings', 'FptnEngineSettingsScreen'),
                              ('AutoModeSettings', 'AutoModeSettingsScreen'), ('OperaSettings', 'OperaEngineSettingsScreen'),
                              ('ByeDpiEngineSettings', 'ByeDpiEngineSettingsScreen'),
                              ('GfVpnSettings', 'GfVpnSettingsScreen'),
                              ('UrnetworkEngineSettings', 'UrnetworkEngineSettingsScreen'),
                              ('SingboxSettings', 'SingboxEngineSettingsScreen'),
                              ('SingboxAdvancedSettings', 'SingboxAdvancedSettingsScreen'), ('StatsHistory', 'TrafficStatsScreen')]:
            with self.subTest(route=route):
                route_pattern = r'TopScreen\.' + route
                require_route(nav, 'RootNavigationScreens', route_pattern, screen)
                branch = re.compile('(' + route_pattern + r'\s*->\s*(?:[\w.]+\.)?)' + re.escape(screen) + r'(?=\s*\()')
                changed, count = branch.subn(r'\1LocalContractRenderer', nav, count=1)
                self.assertEqual(count, 1)
                with self.assertRaises(AssertionError):
                    require_route(changed, 'RootNavigationScreens', route_pattern, screen)
        for path, caller, callee in [
            ('stats/TrafficStatsScreen.kt', 'TrafficStatsScreen', 'TrafficStatsScreenContent'),
            ('stats/TrafficStatsScreen.kt', 'TrafficStatsScreenContent', 'SharedTrafficStatsScreen'),
            ('logs/LogsScreen.kt', 'LogsScreen', 'LogsScreenContent'),
            ('logs/LogsScreen.kt', 'LogsScreenContent', 'LogsBody'),
            ('logs/LogsScreen.kt', 'LogsBody', 'SharedLogsScreen'),
            ('backup/BackupScreen.kt', 'BackupScreen', 'SharedBackupScreen'),
            ('about/AboutScreen.kt', 'AboutScreen', 'SharedAboutScreen'),
            ('settings/engines/FptnEngineSettingsScreen.kt', 'FptnEngineSettingsScreen', 'FptnSharedScreen'),
            ('settings/engines/WarpMasqueSettingsScreen.kt', 'WarpMasqueSettingsScreen', 'WarpMasqueSettingsContent'),
            ('settings/engines/WarpMasqueSettingsScreen.kt', 'WarpMasqueSettingsScreen', 'WarpEngineSettingsScreen'),
            ('settings/engines/WarpMasqueSettingsScreen.kt', 'WarpMasqueSettingsScreen', 'MasqueSettingsScreen'),
            ('settings/engines/MasqueSettingsScreen.kt', 'MasqueSettingsScreen', 'MasqueScreenContent'),
            ('settings/AutoModeSettingsScreen.kt', 'AutoModeSettingsScreen', 'SharedAutoModeScreen'),
            ('settings/engines/OperaEngineSettingsScreen.kt', 'OperaEngineSettingsScreen', 'OperaSettingsScreen'),
            ('settings/engines/ByeDpiEngineSettingsScreen.kt', 'ByeDpiEngineSettingsScreen', 'SharedByeDpiSettingsScreen'),
            ('settings/engines/singbox/SingboxAdvancedSettingsScreen.kt', 'SingboxAdvancedSettingsScreen', 'SingboxAdvancedScreen'),
            ('settings/SettingsScreen.kt', 'SettingsScreen', 'SettingsScreenContent'),
            ('settings/SettingsScreen.kt', 'SettingsScreenContent', 'ContentBody'),
            ('settings/SettingsScreen.kt', 'ContentBody', 'SettingsOverviewContent'),
            ('settings/engines/WarpEngineSettingsScreen.kt', 'WarpEngineSettingsScreen', 'WarpProfileScreen'),
            ('settings/engines/GfVpnSettingsScreen.kt', 'GfVpnSettingsScreen', 'GfVpnSettingsContent'),
            ('settings/engines/GfVpnSettingsScreen.kt', 'GfVpnSettingsScreen', 'gfVpnMainScreen'),
            ('settings/engines/UrnetworkEngineSettingsScreen.kt', 'UrnetworkEngineSettingsScreen', 'UrnetworkLocationScreen'),
            ('settings/engines/UrnetworkEngineSettingsScreen.kt', 'LocationListContent', 'UrnetworkLocationScreen'),
            ('settings/LanguageScreen.kt', 'LanguageScreen', 'LanguageScreenContent'),
            ('settings/LanguageScreen.kt', 'LanguageScreenContent', 'SharedLanguageScreen'),
        ]:
            with self.subTest(caller=caller, callee=callee):
                source = read(ANDROID + path)
                require_call(source, caller, callee)
                require_call_mutations(source, caller, callee)

    def test_desktop_routes_and_adapters(self):
        nav = read(DESKTOP + 'DesktopAppSettingsContent.kt')
        for route, callee in [('Logs', 'AppSettingsLogs'), ('Backup', 'DesktopBackupScreen'), ('Language', 'DesktopLanguageScreen'),
                              ('About', 'DesktopAboutScreen'), ('Fptn', 'AppSettingsFptn'),
                              ('AutoMode', 'AppSettingsAutoMode'), ('Opera', 'AppSettingsOpera'), ('ByeDpi', 'AppSettingsByeDpi'), ('GfVpn', 'AppSettingsGfVpn'),
                              ('Urnetwork', 'AppSettingsUrnetwork'), ('Singbox', 'AppSettingsSingbox'),
                              ('TrafficStats', 'AppSettingsTrafficStats')]:
            pattern = r'settingsDestination\s*==\s*SettingsDestination\.' + route + r'\s*\)\s*\{\s*' + callee + r'\s*\('
            self.assertRegex(body(nav, 'AppSettings'), pattern)
            changed, count = re.subn('(' + pattern[:-len(callee + r'\s*\(')] + ')' + callee,
                                     r'\1LocalContractRenderer', nav, count=1)
            self.assertEqual(count, 1)
            with self.assertRaises(AssertionError):
                self.assertRegex(body(changed, 'AppSettings'), pattern)
        self.assertRegex(body(nav, 'AppSettings'), r'SettingsDestination\.Warp\s*\|\|\s*settingsDestination\s*==\s*SettingsDestination\.Masque\s*\)\s*\{\s*AppSettingsWarpTransports\s*\(')
        for path, caller, callee in [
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
            ('DesktopAppSettingsContent.kt', 'AppSettingsWarp', 'WarpProfileSettingsScreen'),
            ('DesktopAppSettingsContent.kt', 'AppSettingsMasque', 'DesktopMasqueSettingsScreen'),
            ('settings/DesktopMasqueSettingsScreen.kt', 'DesktopMasqueSettingsScreen', 'MasqueScreenContent'),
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
            ('DesktopSettingsPage.kt', 'SettingsPage', 'SettingsOverviewContent'),
            ('settings/WarpProfileSettingsScreen.kt', 'WarpProfileSettingsScreen', 'WarpProfileScreen'),
            ('DesktopAppSettingsContent.kt', 'AppSettingsGfVpn', 'DesktopGfVpnSettingsScreen'),
            ('settings/DesktopGfVpnSettingsScreen.kt', 'DesktopGfVpnSettingsScreen', 'GfVpnSettingsContent'),
            ('settings/DesktopGfVpnSettingsScreen.kt', 'DesktopGfVpnSettingsScreen', 'gfVpnMainScreen'),
            ('DesktopAppSettingsContent.kt', 'AppSettingsUrnetwork', 'UrnetworkDesktopSettingsScreen'),
            ('settings/UrnetworkDesktopSettingsScreen.kt', 'UrnetworkDesktopSettingsScreen', 'UrnetworkLocationScreen'),
        ]:
            with self.subTest(caller=caller, callee=callee):
                source = read(DESKTOP + path)
                require_call(source, caller, callee)
                require_call_mutations(source, caller, callee)

    def test_whole_screen_adapters_render_once_at_root(self):
        for path, function, renderer, allowed in [
            (ANDROID + 'settings/engines/ByeDpiEngineSettingsScreen.kt', 'ByeDpiEngineSettingsScreen', 'SharedByeDpiSettingsScreen', ('BackHandler', 'ByeDpiScreenLabels')),
            (DESKTOP + 'ByeDpiDesktopSettingsScreen.kt', 'ByeDpiDesktopSettingsScreen', 'DesktopByeDpiSettingsEditor', ()),
            (DESKTOP + 'settings/DesktopByeDpiSettings.kt', 'DesktopByeDpiSettingsEditor', 'SharedByeDpiSettingsScreen', ()),
            (ANDROID + 'settings/SettingsScreen.kt', 'ContentBody', 'SettingsOverviewContent', ('SettingsOverviewLink',)),
            (DESKTOP + 'DesktopSettingsPage.kt', 'SettingsPage', 'SettingsOverviewContent', ()),
            (ANDROID + 'stats/TrafficStatsScreen.kt', 'TrafficStatsScreen', 'TrafficStatsScreenContent', ('LaunchedEffect',)),
            (ANDROID + 'stats/TrafficStatsScreen.kt', 'TrafficStatsScreenContent', 'Scaffold', ('BackHandler', 'TrafficStatsLabels')),
            (DESKTOP + 'settings/DesktopTrafficStatsScreen.kt', 'DesktopTrafficStatsScreen', 'SharedTrafficStatsScreen', ('LaunchedEffect', 'TrafficStatsLabels')),
            (ANDROID + 'settings/engines/singbox/SingboxAdvancedSettingsScreen.kt', 'SingboxAdvancedSettingsScreen', 'SingboxAdvancedScreen', ('LaunchedEffect',)),
            (ANDROID + 'settings/engines/OperaEngineSettingsScreen.kt', 'OperaEngineSettingsScreen', 'OperaSettingsScreen', ('LaunchedEffect',)),
            (DESKTOP + 'settings/DesktopOperaSettingsScreen.kt', 'DesktopOperaSettingsScreen', 'OperaSettingsScreen', ('LaunchedEffect',)),
            (ANDROID + 'logs/LogsScreen.kt', 'LogsScreen', 'LogsScreenContent', ('BackHandler',)),
            (ANDROID + 'logs/LogsScreen.kt', 'LogsScreenContent', 'LogsBody', ()),
            (ANDROID + 'logs/LogsScreen.kt', 'LogsBody', 'SharedLogsScreen', ()),
            (DESKTOP + 'DesktopLogsScreen.kt', 'DesktopLogsScreen', 'SharedLogsScreen', ()),
            (ANDROID + 'about/AboutScreen.kt', 'AboutScreen', 'SharedAboutScreen', ('BackHandler',)),
            (DESKTOP + 'settings/DesktopAboutScreen.kt', 'DesktopAboutScreen', 'SharedAboutScreen', ()),
            (ANDROID + 'backup/BackupScreen.kt', 'BackupScreen', 'SharedBackupScreen', ('BackupResultEffects',)),
            (DESKTOP + 'DesktopBackupScreen.kt', 'DesktopBackupScreen', 'SharedBackupScreen', ()),
            (ANDROID + 'settings/LanguageScreen.kt', 'LanguageScreenContent', 'SharedLanguageScreen', ()),
            (DESKTOP + 'settings/DesktopLanguageScreen.kt', 'DesktopLanguageScreen', 'SharedLanguageScreen', ()),
            (ANDROID + 'settings/AutoModeSettingsScreen.kt', 'AutoModeSettingsScreen', 'SharedAutoModeScreen', ('BackHandler',)),
            (DESKTOP + 'settings/DesktopAutoModeSettingsScreen.kt', 'DesktopAutoModeSettingsScreen', 'SharedAutoModeScreen', ()),
        ]:
            with self.subTest(function=function):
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

    def test_shared_ownership_and_both_builds(self):
        owners = {'SettingsOverviewContent': 'settings/SettingsOverviewContent.kt',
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
                  'AboutContent': 'about/AboutContent.kt',
                  'SharedLanguageScreen': 'settings/LanguageScreenContent.kt',
                  'SharedAutoModeScreen': 'settings/SharedAutoModeScreen.kt',
                  'OperaSettingsScreen': 'settings/engines/OperaSettingsContent.kt',
                  'SharedByeDpiSettingsScreen': 'settings/engines/SharedByeDpiSettingsScreen.kt',
                  'SettingsNetworkContent': 'settings/SettingsNetworkSecurityContent.kt',
                  'SettingsSecurityContent': 'settings/SettingsNetworkSecurityContent.kt',
                  'WarpProfileScreen': 'settings/engines/WarpProfileScreen.kt',
                  'GfVpnSettingsContent': 'settings/engines/GfVpnMainScreen.kt',
                  'UrnetworkLocationScreen': 'settings/engines/UrnetworkLocationScreen.kt',
                  'WarpMasqueSettingsContent': 'settings/engines/WarpMasqueSettingsContent.kt',
                  'MasqueScreenContent': 'settings/engines/MasqueScreenContent.kt'}
        sources = {
            source.relative_to(ROOT).as_posix(): source.read_text(encoding='utf-8')
            for platform in (ANDROID, DESKTOP, SHARED)
            for source in (ROOT / platform).rglob('*.kt')
        }
        for symbol, path in owners.items():
            with self.subTest(symbol=symbol):
                owner = SHARED + path
                body(sources[owner], symbol)
                require_owner(sources, symbol, owner)
                for platform in (ANDROID, DESKTOP, SHARED):
                    duplicate = dict(sources)
                    duplicate[platform + 'ContractDuplicate.kt'] = '@Composable fun ' + symbol + '() {}'
                    with self.assertRaises(AssertionError):
                        require_owner(duplicate, symbol, owner)
        for section in ('SettingsConnectionContent', 'EngineSettingsList', 'SettingsNetworkContent',
                        'SettingsSecurityContent', 'SettingsOverviewLinksContent'):
            source = read(SHARED + 'settings/SettingsOverviewContent.kt')
            require_call(source, 'SettingsOverviewContent', section)
            require_call_mutations(source, 'SettingsOverviewContent', section)
        require_root_renderer(read(SHARED + 'settings/SettingsOverviewContent.kt'), 'SettingsOverviewContent', 'LazyColumn')
        require_call(read(SHARED + 'settings/engines/OperaSettingsContent.kt'), 'OperaSettingsScreen', 'OperaSettingsContent')
        require_call(read(SHARED + 'backup/BackupScreenContent.kt'), 'SharedBackupScreen', 'BackupScreenContent')
        require_call(read(SHARED + 'about/AboutContent.kt'), 'SharedAboutScreen', 'AboutContent')
        require_call(read(SHARED + 'settings/engines/FptnSharedScreen.kt'), 'FptnSharedScreen', 'FptnSettingsContent')
        for callee in ('WarpScreenContent', 'WarpProfileListContent', 'WarpActionRow'):
            source = read(SHARED + 'settings/engines/WarpProfileScreen.kt')
            require_call(source, 'WarpProfileScreen', callee)
            require_call_mutations(source, 'WarpProfileScreen', callee)
        for build in ('app/build.gradle.kts', 'desktop/build.gradle.kts'):
            self.assertIn('../shared-ui/src/main/kotlin', read(build))

    def test_warp_editor_is_shared(self):
        android = read(ANDROID + 'settings/engines/WarpEngineSettingsScreen.kt')
        desktop = read(DESKTOP + 'settings/WarpProfileSettingsScreen.kt')
        shared = read(SHARED + 'settings/engines/WarpEditScreen.kt')
        require_call(android, 'WarpEngineSettingsScreen', 'WarpEditScreen')
        require_call(desktop, 'WarpProfileDialogContent', 'WarpEditScreen')
        require_call_mutations(android, 'WarpEngineSettingsScreen', 'WarpEditScreen')
        require_call_mutations(desktop, 'WarpProfileDialogContent', 'WarpEditScreen')
        for callee in ('Scaffold', 'TopAppBar', 'WarpEditorFields', 'WarpDoHSection'):
            require_call(shared, 'WarpEditScreen', callee)
            require_call_mutations(shared, 'WarpEditScreen', callee)
        for platform in (ANDROID, DESKTOP):
            for source in (ROOT / platform).rglob('*.kt'):
                code = clean(source.read_text(encoding='utf-8'))
                self.assertNotRegex(code, r'\bfun\s+WarpEditScreen\s*\(')
                self.assertNotRegex(code, r'(?<![\w.])WarpEditorFields\s*\(')

    def test_singbox_main_branch(self):
        android = read(ANDROID + 'settings/engines/singbox/SingboxEngineSettingsScreen.kt')
        desktop = read(DESKTOP + 'settings/SingboxProfileSettingsScreen.kt')
        adapter = read(DESKTOP + 'settings/DesktopSingboxMainAdapter.kt')
        shared = read(SHARED + 'settings/engines/SingboxMainScreen.kt')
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
        for caller, callee in (
            ('SingboxMainScreen', 'SingboxSettingsContent'),
            ('SingboxMainScreen', 'SingboxMainGroupItem'),
            ('SingboxMainScreen', 'SingboxMainProfileItem'),
            ('SingboxMainGroupItem', 'SingboxSubscriptionHeader'),
            ('SingboxMainProfileItem', 'SingboxProfileSelectionRow'),
        ):
            with self.subTest(caller=caller, callee=callee):
                require_call(shared, caller, callee)
                require_call_mutations(shared, caller, callee)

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
        require_call(read(DESKTOP + 'OzeroDesktopTheme.kt'), 'OzeroDesktopTheme', 'OzeroTheme')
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
            'AutoMode ByeDpi Dns Fptn GfVpn Masque Opera Urnetwork Warp Singbox Language Logs TrafficStats Backup About'.split()))
        require_route(read(DESKTOP + 'DesktopAppContent.kt'), 'DesktopHomeSessionContent',
                      r'DesktopTab\.Settings', 'AppSettings')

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
        desktop = 'fun Settings() { if (settingsDestination == SettingsDestination.About) { DesktopAboutScreen() } }'
        pattern = r'settingsDestination\s*==\s*SettingsDestination\.About\s*\)\s*\{\s*DesktopAboutScreen\s*\('
        self.assertRegex(body(desktop, 'Settings'), pattern)
        with self.assertRaises(AssertionError):
            self.assertRegex(body(desktop.replace('DesktopAboutScreen()', 'RenamedLocalAbout()'), 'Settings'), pattern)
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
        for renderer in ('LogsScreenContent', 'LogsBody', 'SharedLogsScreen'):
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

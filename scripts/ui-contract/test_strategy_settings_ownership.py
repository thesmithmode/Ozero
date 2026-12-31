"""The Android route must use the shared settings renderer."""

import re
import unittest

from test_shared_routes import ROOT, ANDROID, DESKTOP, SHARED, body, clean, outer_code, require_call, require_call_mutations, require_root_renderer, remove_dead_blocks


def require_sheet(source, function, condition, renderer, *, nested=False):
    code = remove_dead_blocks(body(source, function))
    condition_pattern = r'\s*'.join(re.escape(part) for part in condition.split())
    pattern = r'\bif\s*\(\s*' + condition_pattern + r'\s*\)\s*\{'
    matches = list(re.finditer(pattern, code))
    if len(matches) != 1:
        raise AssertionError(f'{function}: expected one branch for {condition}')
    opening = matches[0].end() - 1
    depth = 1
    end = opening + 1
    while end < len(code) and depth:
        depth += (code[end] == '{') - (code[end] == '}')
        end += 1
    if depth:
        raise AssertionError(f'{function}: unbalanced branch for {condition}')
    branch = 'fun ContractBranch() {' + code[opening + 1:end - 1] + '}'
    require_call(branch, 'ContractBranch', renderer, nested=nested)
    require_call_mutations(branch, 'ContractBranch', renderer, nested=nested)


def require_saved_editor_callbacks(source):
    screen = remove_dead_blocks(body(source, 'StrategyTestScreen'))
    patterns = (
        r'onDelete\s*=\s*viewModel\s*::\s*onDeleteSaved\b',
        r'onEdit\s*=\s*viewModel\s*::\s*onEdit\b',
        r'onAddManual\s*=\s*viewModel\s*::\s*onAddManual\b',
    )
    if not all(re.search(pattern, screen) for pattern in patterns):
        raise AssertionError('Android saved editor must forward the actual mutation and its receipt')


def require_desktop_strategy_branch(source):
    code = remove_dead_blocks(body(source, 'AppSettingsByeDpi'))
    matches = list(re.finditer(r'\bif\s*\(\s*strategyOpen\s*\)\s*\{', code))
    if len(matches) != 1:
        raise AssertionError('AppSettingsByeDpi: expected one strategy branch')
    opening = matches[0].end()
    end, depth = opening, 1
    while end < len(code) and depth:
        depth += (code[end] == '{') - (code[end] == '}')
        end += 1
    if depth:
        raise AssertionError('AppSettingsByeDpi: unbalanced strategy branch')
    branch = 'fun ContractBranch() {' + code[opening:end - 1] + '}'
    require_root_renderer(branch, 'ContractBranch', 'DesktopByeDpiStrategyScreen', ('LaunchedEffect',))
    branch_code = outer_code(body(branch, 'ContractBranch'), '(')
    calls = set(re.findall(r'(?<![\w.@])([A-Z]\w*)\s*(?=[({])', branch_code))
    extra = calls - {'LaunchedEffect', 'DesktopByeDpiStrategyScreen'}
    composables = set(re.findall(r'@Composable\s+(?:(?:private|internal|public)\s+)?fun\s+'
                                 r'(?:[\w.]+\.)?(\w+)\s*\(', clean(source)))
    extra.update(name for name in composables if name != 'DesktopByeDpiStrategyScreen'
                 and re.search(r'(?<![\w.])' + re.escape(name) + r'\s*(?=[({])', branch_code))
    if extra:
        raise AssertionError(f'AppSettingsByeDpi: additional strategy UI {sorted(extra)}')


class StrategySettingsOwnershipTest(unittest.TestCase):
    def test_sheet_branch_rejects_replaced_or_misplaced_renderer(self):
        cases = (
            (ANDROID + 'strategy/StrategyTestScreen.kt', 'StrategyTestScreen', 'showSettings', 'SharedStrategySettingsSheet'),
            (ANDROID + 'strategy/StrategyTestScreen.kt', 'StrategyTestScreen', 'showDomainLists', 'SharedStrategyDomainListsSheet'),
            (ANDROID + 'strategy/StrategyTestScreen.kt', 'StrategyTestScreen', 'showSaved', 'SharedSavedStrategiesSheet'),
            (DESKTOP + 'DesktopByeDpiStrategyScreen.kt', 'DesktopByeDpiStrategyScreen', 'sheet == SheetTarget.DomainLists && availableGroups != null', 'SharedStrategyDomainListsSheet'),
            (DESKTOP + 'DesktopByeDpiStrategyScreen.kt', 'DesktopByeDpiStrategyScreen', 'sheet == SheetTarget.Saved', 'SharedSavedStrategiesSheet'),
            (DESKTOP + 'DesktopByeDpiStrategyScreen.kt', 'DesktopByeDpiStrategyScreen', 'sheet == SheetTarget.Settings', 'DesktopStrategySettingsSheet'),
        )
        for path, function, condition, renderer in cases:
            with self.subTest(path=path, renderer=renderer):
                source = (ROOT / path).read_text()
                changed = source.replace(renderer + '(', 'LocalContractRenderer(', 1)
                with self.assertRaises(AssertionError):
                    require_sheet(changed, function, condition, renderer, nested=condition == 'showSettings')
                # A call under a different condition must not satisfy this branch.
                changed = changed.replace('if (' + condition + ') {',
                                          'if (otherCondition) { ' + renderer + '() }\n    if (' + condition + ') {', 1)
                with self.assertRaises(AssertionError):
                    require_sheet(changed, function, condition, renderer, nested=condition == 'showSettings')

    def test_desktop_strategy_branch_has_only_the_shared_screen(self):
        source = (ROOT / DESKTOP / 'DesktopAppSettingsContent.kt').read_text()
        require_desktop_strategy_branch(source)
        anchor = 'DesktopByeDpiStrategyScreen('
        mutations = (
            ('Column { DesktopHeader(onBack = {}); ' + anchor, ' }'),
            ('DesktopHeader(onBack = {}); ' + anchor, ''),
            ('if (condition) { Card {} }; ' + anchor, ''),
            ('DesktopByeDpiStrategyScreen(); ' + anchor, ''),
        )
        for replacement, suffix in mutations:
            with self.subTest(replacement=replacement):
                changed = source.replace(anchor, replacement, 1)
                if suffix:
                    changed = changed.replace('        return\n    }', suffix + '\n        return\n    }', 1)
                self.assertNotEqual(source, changed)
                with self.assertRaises(AssertionError):
                    require_desktop_strategy_branch(changed)

    def test_desktop_strategy_branch_accepts_effect_and_direct_screen(self):
        source = ('fun AppSettingsByeDpi() { if (strategyOpen) { '
                  'LaunchedEffect(Unit) { loadByeDpiStrategyHistory() }; '
                  'DesktopByeDpiStrategyScreen(onBack = { strategyOpen = false }); return } }')
        require_desktop_strategy_branch(source)
        for extra in ('Column { DesktopHeader() }', 'DesktopHeader()', 'if (show) { Card {} }'):
            with self.subTest(extra=extra), self.assertRaises(AssertionError):
                require_desktop_strategy_branch(source.replace('DesktopByeDpiStrategyScreen(', extra + '; DesktopByeDpiStrategyScreen('))

    def test_desktop_route_uses_android_screen_and_sheets(self):
        source = (ROOT / DESKTOP / 'DesktopByeDpiStrategyScreen.kt').read_text()
        require_call(source, 'DesktopByeDpiStrategyScreen', 'SharedStrategyTestScaffold')
        require_call_mutations(source, 'DesktopByeDpiStrategyScreen', 'SharedStrategyTestScaffold')
        require_sheet(source, 'DesktopByeDpiStrategyScreen',
                      'sheet == SheetTarget.DomainLists && availableGroups != null', 'SharedStrategyDomainListsSheet')
        require_sheet(source, 'DesktopByeDpiStrategyScreen', 'sheet == SheetTarget.Saved', 'SharedSavedStrategiesSheet')
        require_sheet(source, 'DesktopByeDpiStrategyScreen', 'sheet == SheetTarget.Settings', 'DesktopStrategySettingsSheet')
        self.assertNotRegex(source, r'\b(?:LazyColumn|DropdownMenu|OutlinedButton|AlertDialog|ModalBottomSheet|Card)\s*\(')
        self.assertNotRegex(source, r'fun\s+(?:StrategyResultCard|SavedStrategyRow|StrategyDomainSelector)\s*\(')

    def test_desktop_settings_adapter_uses_shared_sheet(self):
        source = (ROOT / DESKTOP / 'DesktopStrategySettingsSheet.kt').read_text()
        require_call(source, 'DesktopStrategySettingsSheet', 'SharedStrategySettingsSheet', nested=True)
        require_call_mutations(source, 'DesktopStrategySettingsSheet', 'SharedStrategySettingsSheet', nested=True)

    def test_android_route_uses_shared_settings_sheet(self):
        source = (ROOT / ANDROID / 'strategy/StrategyTestScreen.kt').read_text()
        require_sheet(source, 'StrategyTestScreen', 'showSettings', 'SharedStrategySettingsSheet', nested=True)
        screen = body(source, 'StrategyTestScreen')
        self.assertRegex(screen, r'onSettingsChange\s*=\s*viewModel\s*::\s*onSettingsChange')
        self.assertRegex(screen, r'enabled\s*=\s*!\s*isRunning')

    def test_android_route_uses_shared_scaffold(self):
        source = (ROOT / ANDROID / 'strategy/StrategyTestScreen.kt').read_text()
        require_call(source, 'StrategyTestScreen', 'StrategyTestScaffold')
        require_call_mutations(source, 'StrategyTestScreen', 'StrategyTestScaffold')
        require_call(source, 'StrategyTestScaffold', 'SharedStrategyTestScaffold')
        require_call_mutations(source, 'StrategyTestScaffold', 'SharedStrategyTestScaffold')
        wrapper = body(source, 'StrategyTestScaffold')
        for callback in ('onBack', 'onShowSheet', 'onModeChange', 'onRunToggle', 'onToggleSave'):
            self.assertRegex(wrapper, rf'{callback}\s*=\s*{callback}\b')
        self.assertRegex(wrapper, r'onApply\s*=\s*onApply\b')

    def test_android_route_uses_shared_domain_lists(self):
        source = (ROOT / ANDROID / 'strategy/StrategyTestScreen.kt').read_text()
        require_sheet(source, 'StrategyTestScreen', 'showDomainLists', 'SharedStrategyDomainListsSheet')
        screen = body(source, 'StrategyTestScreen')
        for callback, method in (('onToggle', 'onToggleDomainList'), ('onAdd', 'onAddDomainList'),
                                 ('onDelete', 'onDeleteDomainList'), ('onReset', 'onResetDomainLists')):
            self.assertRegex(screen, rf'{callback}\s*=\s*viewModel\s*::\s*{method}\b')
        shared = (ROOT / SHARED / 'strategy/SharedStrategyDomainListsSheet.kt').read_text()
        self.assertRegex(shared, r'fun\s+AddDomainListDialog\s*\(')
        self.assertNotRegex(source, r'fun\s+(?:DomainListsSheet|AddDomainListDialog)\s*\(')

    def test_android_route_uses_shared_saved_strategies(self):
        source = (ROOT / ANDROID / 'strategy/StrategyTestScreen.kt').read_text()
        require_sheet(source, 'StrategyTestScreen', 'showSaved', 'SharedSavedStrategiesSheet')
        require_saved_editor_callbacks(source)
        mutations = (
            ('onEdit = viewModel::onEdit', 'onEdit = { _, _, _, _ -> Unit }'),
            ('onAddManual = viewModel::onAddManual', 'onAddManual = { _, _, _ -> Unit }'),
        )
        for original, replacement in mutations:
            with self.subTest(replacement=replacement), self.assertRaises(AssertionError):
                require_saved_editor_callbacks(source.replace(original, replacement, 1))
        shared = (ROOT / SHARED / 'strategy/SharedSavedStrategiesSheet.kt').read_text()
        self.assertRegex(shared, r'fun\s+SavedStrategyEditDialog\s*\(')
        self.assertNotRegex(source, r'fun\s+(?:SavedStrategiesSheet|SavedStrategyEditDialog)\s*\(')

    def test_desktop_compiles_shared_domain_model(self):
        build = (ROOT / 'desktop/build.gradle.kts').read_text()
        self.assertIn('../shared-ui/src/main/kotlin', build)
        self.assertNotIn('../app/src/main/java/ru/ozero/app/ui/strategy/DomainList.kt', build)
        self.assertTrue((ROOT / SHARED / 'strategy/DomainList.kt').is_file())

    def test_scaffold_visual_has_one_owner(self):
        shared = (ROOT / SHARED / 'strategy/SharedStrategyTestScaffold.kt').read_text()
        android = (ROOT / ANDROID / 'strategy/StrategyTestScreen.kt').read_text()
        for name in ('StrategyTopBarActions', 'ScanModeSelector', 'EvolutionStateCard',
                     'EvolutionTopChromosomes', 'StrategyRow'):
            self.assertRegex(shared, rf'fun\s+{name}\s*\(')
            self.assertNotRegex(android, rf'fun\s+{name}\s*\(')

    def test_settings_visual_has_one_owner(self):
        shared = (ROOT / SHARED / 'strategy/SharedStrategySettingsSheet.kt').read_text()
        android = (ROOT / ANDROID / 'strategy/StrategyTestScreen.kt').read_text()
        self.assertRegex(shared, r'fun\s+SharedStrategySettingsSheet\s*\(')
        self.assertNotRegex(android, r'fun\s+(?:Shared)?StrategySettingsSheet\s*\(')
        self.assertNotRegex(android, r'fun\s+CustomStrategiesSection\s*\(')
        self.assertIsNotNone(re.search(r'onSettingsChange\s*\(', body(shared, 'SharedStrategySettingsSheet')))


if __name__ == '__main__':
    unittest.main()

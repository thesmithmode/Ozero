"""The Android route must use the shared settings renderer."""

import re
import unittest

from test_shared_routes import ROOT, ANDROID, DESKTOP, SHARED, body, require_call, require_call_mutations


class StrategySettingsOwnershipTest(unittest.TestCase):
    def test_desktop_route_uses_android_screen_and_sheets(self):
        source = (ROOT / DESKTOP / 'DesktopByeDpiStrategyScreen.kt').read_text()
        for renderer in ('SharedStrategyTestScaffold', 'SharedStrategyDomainListsSheet', 'SharedSavedStrategiesSheet'):
            require_call(source, 'DesktopByeDpiStrategyScreen', renderer)
            require_call_mutations(source, 'DesktopByeDpiStrategyScreen', renderer)
        self.assertNotRegex(source, r'\b(?:LazyColumn|DropdownMenu|OutlinedButton|AlertDialog|ModalBottomSheet|Card)\s*\(')
        self.assertNotRegex(source, r'fun\s+(?:StrategyResultCard|SavedStrategyRow|StrategyDomainSelector)\s*\(')

    def test_android_route_uses_shared_settings_sheet(self):
        source = (ROOT / ANDROID / 'strategy/StrategyTestScreen.kt').read_text()
        require_call(source, 'StrategyTestScreen', 'SharedStrategySettingsSheet')
        require_call_mutations(source, 'StrategyTestScreen', 'SharedStrategySettingsSheet')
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
        self.assertRegex(wrapper, r'onApply\s*\(\s*command\s*\)')

    def test_android_route_uses_shared_domain_lists(self):
        source = (ROOT / ANDROID / 'strategy/StrategyTestScreen.kt').read_text()
        require_call(source, 'StrategyTestScreen', 'SharedStrategyDomainListsSheet')
        require_call_mutations(source, 'StrategyTestScreen', 'SharedStrategyDomainListsSheet')
        screen = body(source, 'StrategyTestScreen')
        for callback, method in (('onToggle', 'onToggleDomainList'), ('onAdd', 'onAddDomainList'),
                                 ('onDelete', 'onDeleteDomainList'), ('onReset', 'onResetDomainLists')):
            self.assertRegex(screen, rf'{callback}\s*=\s*viewModel\s*::\s*{method}\b')
        shared = (ROOT / SHARED / 'strategy/SharedStrategyDomainListsSheet.kt').read_text()
        self.assertRegex(shared, r'fun\s+AddDomainListDialog\s*\(')
        self.assertNotRegex(source, r'fun\s+(?:DomainListsSheet|AddDomainListDialog)\s*\(')

    def test_android_route_uses_shared_saved_strategies(self):
        source = (ROOT / ANDROID / 'strategy/StrategyTestScreen.kt').read_text()
        require_call(source, 'StrategyTestScreen', 'SharedSavedStrategiesSheet')
        require_call_mutations(source, 'StrategyTestScreen', 'SharedSavedStrategiesSheet')
        screen = body(source, 'StrategyTestScreen')
        for callback, method in (('onDelete', 'onDeleteSaved'), ('onEdit', 'onEdit'), ('onAddManual', 'onAddManual')):
            self.assertRegex(screen, rf'{callback}\s*=\s*viewModel\s*::\s*{method}\b')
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

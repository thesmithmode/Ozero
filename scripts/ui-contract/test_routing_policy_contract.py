"""Production routing chain; commit together with the shared policy screen."""
import re
import unittest

from test_shared_routes import (
    ANDROID, DESKTOP, ROUTING_OWNER, body, body_span, clean, outer_code, read,
    require_call, require_call_mutations, require_root_renderer, require_route, require_shared_renderer,
)


ADAPTERS = (
    (ANDROID + 'splittunnel/AndroidRoutingPolicyScreen.kt', 'AndroidRoutingPolicyScreen'),
    (DESKTOP + 'settings/DesktopRoutingScreen.kt', 'DesktopRoutingScreen'),
)


def require_android_policy_branch(source):
    code = body(source, 'SplitTunnelScreen')
    branches = list(re.finditer(r'\bif\s*\(\s*routingOpen\s*\)\s*\{(\s*)}', outer_code(code, '{')))
    if len(branches) != 1:
        raise AssertionError('expected one routingOpen branch')
    start, end = branches[0].span(1)
    if not re.fullmatch(r'\s*AndroidRoutingPolicyScreen\s*\(\s*\)\s*;?\s*return\s*;?\s*',
                        outer_code(code[start:end])):
        raise AssertionError('routingOpen must display the policy adapter and return')


def require_policy_adapter(source, adapter):
    if not re.search(r'(?m)^\s*import\s+ru\.ozero\.shared\.routing\.RoutingPolicyScreen\s*$', clean(source)):
        raise AssertionError(f'{adapter}: expected the shared policy import')
    if adapter == 'DesktopRoutingScreen':
        require_root_renderer(source, adapter, 'RoutingPolicyScreen', ('RevealRoutingEditor',))
        return
    require_root_renderer(source, adapter, 'Scaffold', ('AndroidRoutingEditorEffects',))
    code = body(source, adapter)
    content = re.search(r'\bScaffold\s*\(\s*\)\s*\{(\s*)}', outer_code(code))
    if not content:
        raise AssertionError('expected Android policy in Scaffold content')
    start, end = body_span(source, adapter)
    scoped = source[:start] + code[content.start(1):content.end(1)] + source[end:]
    require_root_renderer(scoped, adapter, 'RoutingPolicyScreen')


def require_matching_policy_labels(source, adapter):
    code = body(source, adapter)
    # These slots introduce platform-only copy into the shared policy screen.
    if re.search(r'\b(?:emptyLabel|afterPresetButtons)\s*=', clean(code)):
        raise AssertionError(f'{adapter}: platform-only policy text')
    # The add label must remain the resource itself, including at the group limit.
    label = (r'desktopString\s*\(\s*"routing_groups_add"\s*\)'
             if adapter == 'DesktopRoutingScreen' else
             r'stringResource\s*\(\s*R\.string\.routing_groups_add\s*\)')
    starts = list(re.finditer(r'\badd\s*=\s*(?=desktopString\s*\(|stringResource\s*\()', code))
    start, end = body_span(source, adapter)
    original = source[start:end]
    if len(starts) != 1 or not re.match(r'\badd\s*=\s*' + label + r'\s*,', original[starts[0].start():]):
        raise AssertionError(f'{adapter}: group add label must not include platform-only text')


class RoutingPolicyContract(unittest.TestCase):
    def test_platform_policy_slots_do_not_add_copy(self):
        for path, adapter in ADAPTERS:
            source = read(path)
            require_matching_policy_labels(source, adapter)
            for injected in (
                'emptyLabel = "Extra",',
                'afterPresetButtons = { Text("Extra") },',
            ):
                changed = source.replace('groups = RoutingPolicyGroupOptions(', injected + '\n groups = RoutingPolicyGroupOptions(', 1)
                self.assertNotEqual(source, changed)
                with self.subTest(adapter=adapter, injected=injected), self.assertRaises(AssertionError):
                    require_matching_policy_labels(changed, adapter)
            changed = re.sub(r'(\badd\s*=\s*(?:desktopString|stringResource)\([^\n]*?\))\s*,',
                             r'\1 + " (10/10)",', source, count=1)
            self.assertNotEqual(source, changed)
            with self.subTest(adapter=adapter, injected='group count'), self.assertRaises(AssertionError):
                require_matching_policy_labels(changed, adapter)
            correct = ('desktopString("routing_groups_add")' if adapter == 'DesktopRoutingScreen'
                       else 'stringResource(R.string.routing_groups_add)')
            wrong = ('desktopString("routing_groups_heading")' if adapter == 'DesktopRoutingScreen'
                     else 'stringResource(R.string.routing_groups_heading)')
            changed = source.replace('add = ' + correct, 'add = ' + wrong, 1)
            self.assertNotEqual(source, changed)
            for decoy in ('', '// add = ' + correct + ',\n',
                          'val decoy = "add = ' + correct.replace('"', '\\"') + ',"\n'):
                with self.subTest(adapter=adapter, decoy=decoy), self.assertRaises(AssertionError):
                    require_matching_policy_labels(changed.replace('groups = RoutingPolicyGroupOptions(',
                                                                   decoy + 'groups = RoutingPolicyGroupOptions(', 1), adapter)

    def test_policy_copy_in_another_production_file_is_rejected(self):
        source = read(ROUTING_OWNER)
        renamed = source.replace('fun RoutingPolicyScreen(', 'fun AlternatePolicy(')
        modified = renamed.replace('slots.preview()', 'slots.otherPreview()')
        self.assertNotEqual(source, renamed)
        self.assertNotEqual(renamed, modified)
        for root in (ANDROID, DESKTOP, 'shared-ui/src/main/kotlin/'):
            for kind, copy in (('original', source), ('renamed', renamed), ('modified', modified)):
                sources = {ROUTING_OWNER: source, root + 'Alternate.kt': copy}
                with self.subTest(root=root, kind=kind), self.assertRaises(AssertionError):
                    require_shared_renderer(sources, 'RoutingPolicyScreen', ROUTING_OWNER)

    def test_policy_adapter_cannot_substitute_a_local_renderer(self):
        for path, adapter in ADAPTERS:
            source = read(path)
            for replacement in (
                'LocalPolicy(',
                'val unused = @Composable { RoutingPolicyScreen() }; LocalPolicy(',
                'val RoutingPolicyScreen = @Composable { LocalPolicy() }; RoutingPolicyScreen(',
                'if (useShared) RoutingPolicyScreen() else LocalPolicy(',
            ):
                changed = source.replace(' RoutingPolicyScreen(', ' ' + replacement, 1)
                self.assertNotEqual(source, changed)
                with self.subTest(adapter=adapter, replacement=replacement), self.assertRaises(AssertionError):
                    require_policy_adapter(changed, adapter)
            changed = source.replace('import ru.ozero.shared.routing.RoutingPolicyScreen\n',
                                     'import platform.LocalPolicy as RoutingPolicyScreen\n')
            self.assertNotEqual(source, changed)
            with self.subTest(adapter=adapter), self.assertRaises(AssertionError):
                require_policy_adapter(changed, adapter)

    def test_android_production_chain(self):
        navigation = read(ANDROID + 'RootNavigationScreens.kt')
        require_route(navigation, 'RootNavigationGeneralScreens', r'TopScreen\.SplitTunnel', 'SplitTunnelScreen')
        screen = read(ANDROID + 'splittunnel/SplitTunnelScreen.kt')
        changed = screen.replace(' AndroidRoutingPolicyScreen(', ' LocalPolicy(', 1)
        changed = changed.replace('if (routingOpen) {',
                                  'val unused = @Composable { AndroidRoutingPolicyScreen() }; if (routingOpen) {')
        with self.assertRaises(AssertionError):
            require_android_policy_branch(changed)
        require_android_policy_branch(screen)
        require_call(screen, 'SplitTunnelScreen', 'AndroidRoutingPolicyScreen', nested=True)
        require_call_mutations(screen, 'SplitTunnelScreen', 'AndroidRoutingPolicyScreen', nested=True)

    def test_desktop_production_chain(self):
        navigation = read(DESKTOP + 'DesktopAppContent.kt')
        require_route(navigation, 'DesktopHomeSessionContent', r'DesktopTab\.SplitTunnel', 'AppSplitTunnel')
        screen = read(DESKTOP + 'DesktopAppSettingsContent.kt')
        require_call(screen, 'AppSplitTunnel', 'DesktopRoutingScreen')
        require_call_mutations(screen, 'AppSplitTunnel', 'DesktopRoutingScreen')

    def test_both_platform_adapters_use_the_shared_screen(self):
        sources = {path: read(path) for path, _ in ADAPTERS}
        sources[ROUTING_OWNER] = read(ROUTING_OWNER)
        for source in sources.values():
            self.assertNotIn('RoutingPolicyEditingControls', source)
            self.assertNotIn('desktop_routing_edit_defaults', source)
            self.assertNotIn('desktop_routing_edit_groups', source)
        for path, adapter in ADAPTERS:
            with self.subTest(adapter=adapter):
                source = sources[path]
                require_policy_adapter(source, adapter)
                require_call_mutations(source, adapter, 'RoutingPolicyScreen', nested=True)

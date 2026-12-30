import re
import unittest

from test_shared_routes import (
    ANDROID, ANDROID_ROUTES, DESKTOP, SHARED, body_span, read, require_call, require_desktop_routes,
    require_no_copy, require_root_renderer, require_android_routes, require_adapter_call,
    require_call_mutations, require_owner,
)


def replace_body(source, name, transform):
    start, end = body_span(source, name)
    return source[:start] + transform(source[start:end]) + source[end:]


class RouteGuards(unittest.TestCase):
    def test_singbox_chain_presentation_is_shared_by_both_routes(self):
        owner = SHARED + 'settings/engines/SingboxChainPresentation.kt'
        sources = {owner: read(owner)}
        for path, function in (
            (ANDROID + 'settings/engines/singbox/SingboxEngineSettingsScreen.kt', 'singboxMainState'),
            (DESKTOP + 'settings/DesktopSingboxMainAdapter.kt', 'DesktopSingboxMain'),
        ):
            source = read(path)
            sources[path] = source
            require_call(source, function, 'singboxChainPresentation')
            require_call_mutations(source, function, 'singboxChainPresentation')
            changed = source + '\nfun singboxChainPresentation() {}\n'
            with self.subTest(path=path), self.assertRaises(AssertionError):
                require_owner({owner: sources[owner], path: changed}, 'singboxChainPresentation', owner)
        require_owner(sources, 'singboxChainPresentation', owner)

    def test_string_and_model_setup_are_not_additional_renderers(self):
        source = '''fun Adapter() {
            val labels = Labels(title = "Screen()")
            val title = "if (flag) LegacyScreen()"
            SharedScreen(labels, title)
        }'''
        require_root_renderer(source, 'Adapter', 'SharedScreen', ('Labels',))

    def test_whole_screen_cannot_be_hidden_or_supplemented(self):
        for path, function, allowed in (
            (ANDROID + 'about/AboutScreen.kt', 'AboutScreen', ('BackHandler',)),
            (DESKTOP + 'settings/DesktopAboutScreen.kt', 'DesktopAboutScreen', ()),
        ):
            source = read(path)
            renderer = 'SharedAboutScreen'
            require_root_renderer(source, function, renderer, allowed)
            for transform in (
                lambda code: 'if (useShared) {' + code + '} else { Copy() }',
                lambda code: 'val unused = @Composable {' + code + '}; Copy()',
                lambda code: 'return; ' + code,
                lambda code: 'fun unused() = SharedAboutScreen(); Copy()',
                lambda code: 'val SharedAboutScreen = @Composable { Copy() }; ' + code,
                lambda code: 'Wrapper {' + code + '}',
            ):
                changed = replace_body(source, function, transform)
                with self.subTest(function=function, changed=changed), self.assertRaises(AssertionError):
                    require_call(changed, function, renderer)
            for extra in (
                'if (enabled) { Copy() }', 'run { Copy() }', 'if (enabled) { SharedAboutScreen() }',
                'other.package.Copy()', 'if (enabled) { extraUi() }', 'extraUi()',
                'if (enabled) { other.package.AlternateScreen() }',
            ):
                changed = replace_body(source, function, lambda code: code + '\n' + extra)
                changed += '\n@Composable private fun extraUi() { Text("copy") }'
                changed += '\n@Composable private fun Copy() { Text("copy") }'
                with self.subTest(function=function, extra=extra), self.assertRaises(AssertionError):
                    require_root_renderer(changed, function, renderer, allowed)

    def test_navigation_has_one_active_branch_per_destination(self):
        for path, function, guard, renderer, route, duplicate in (
            (ANDROID + 'RootNavigationScreens.kt', 'RootNavigationGeneralScreens', require_android_routes,
             'AboutScreen', '.Logs', '.About'),
            (DESKTOP + 'DesktopAppSettingsContent.kt', 'AppSettings', require_desktop_routes,
             'AppSettingsOpera', '.Fptn', '.Opera'),
            (DESKTOP + 'DesktopAppSettingsContent.kt', 'AppGeneralSettings', require_desktop_routes,
             'DesktopAboutScreen', '.Logs', '.About'),
        ):
            source = read(path)
            guard(source)
            for transform in (
                lambda code: 'if (useShared) {' + code + '} else { Copy() }',
                lambda code: 'fun unused() {' + code + '}; Copy()',
                lambda code: 'return; ' + code,
                lambda code: code + '\nCopy()',
                lambda code: re.sub(r'\b' + renderer + r'\s*\(', r'Copy(); \g<0>', code),
                lambda code: code.replace(route, duplicate),
                lambda code: re.sub(r'\b' + renderer + r'\s*\(', r'if (flag) \g<0>', code),
            ):
                changed = replace_body(source, function, transform)
                self.assertNotEqual(source, changed)
                with self.subTest(function=function, changed=changed), self.assertRaises(AssertionError):
                    guard(changed)

    def test_android_dispatch_tree_rejects_mutations(self):
        source = read(ANDROID + 'RootNavigationScreens.kt')
        require_android_routes(source)
        for function, routes in ANDROID_ROUTES.items():
            for route, renderer in routes.items():
                renderer = renderer.rsplit('.', 1)[-1]
                pattern = r'(TopScreen\.' + route + r'\s*->\s*(?:[\w.]+\.)?)' + renderer + r'(?=\s*\()'
                for replacement in (r'\1OtherScreen', r'\1' + renderer + '(); OtherScreen'):
                    changed, count = re.subn(pattern, replacement, source, count=1)
                    self.assertEqual(1, count)
                    with self.subTest(route=route, replacement=replacement), self.assertRaises(AssertionError):
                        require_android_routes(changed)
                changed = source.replace('TopScreen.' + route + ' ->', 'TopScreen.NotARoute ->', 1)
                self.assertNotEqual(source, changed)
                with self.subTest(route=route), self.assertRaises(AssertionError):
                    require_android_routes(changed)
                duplicate = next(other for other in routes if other != route)
                changed = source.replace('TopScreen.' + route + ' ->', 'TopScreen.' + duplicate + ' ->', 1)
                with self.subTest(route=route, duplicate=duplicate), self.assertRaises(AssertionError):
                    require_android_routes(changed)
                changed, count = re.subn(pattern, r'\1other.package.' + renderer, source, count=1)
                self.assertEqual(1, count)
                with self.subTest(route=route, qualified=True), self.assertRaises(AssertionError):
                    require_android_routes(changed)
        for original, replacement in (
            ('!renderEngineDestination(destination)', 'renderEngineDestination(destination)'),
            ('renderEngineDestination(destination)', 'otherDestination(destination)'),
            ('renderEngineDestination(destination)', 'renderEngineDestination(otherDestination)'),
            ('RootNavigationGeneralScreens(destination, viewModel)', 'OtherScreens(destination, viewModel)'),
            ('RootNavigationGeneralScreens(destination, viewModel)', 'RootNavigationGeneralScreens(destination, otherModel)'),
            ('else -> return false', 'else -> return true'),
            ('return true\n}', 'return false\n}'),
            ('import ru.ozero.app.ui.about.AboutScreen', 'import other.AboutScreen'),
            ('import ru.ozero.app.ui.about.AboutScreen', 'import other.Copy as AboutScreen'),
        ):
            changed = source.replace(original, replacement, 1)
            self.assertNotEqual(source, changed)
            with self.subTest(original=original), self.assertRaises(AssertionError):
                require_android_routes(changed)

    def test_desktop_settings_reject_misrouted_destinations_and_fallbacks(self):
        source = read(DESKTOP + 'DesktopAppSettingsContent.kt')
        for function, original, replacement in (
            ('AppSettings', 'SettingsDestination.Masque', 'SettingsDestination.Warp'),
            ('AppSettings', 'AppGeneralSettings(modifier)', 'AppGeneralSettings(Modifier)'),
            ('AppSettings', 'SettingsDestination.Dns', 'SettingsDestination.Logs'),
            ('AppGeneralSettings', 'requireNotNull(settingsDestination)', 'SettingsDestination.Language'),
            ('AppGeneralSettings', 'when (settingsDestination)', 'when (SettingsDestination.Backup)'),
        ):
            changed = replace_body(source, function, lambda code: code.replace(original, replacement, 1))
            self.assertNotEqual(source, changed)
            with self.subTest(original=original), self.assertRaises(AssertionError):
                require_desktop_routes(changed)

    def test_intermediate_desktop_adapter_cannot_render_a_second_screen(self):
        source = read(DESKTOP + 'DesktopAppSettingsContent.kt')
        caller = 'AppSettingsLogs'
        require_adapter_call(source, caller, 'DesktopLogsScreen')
        for extra in ('Copy()', 'if (legacy) { LegacyScreen() }'):
            changed = replace_body(source, caller, lambda code: extra + '\n' + code)
            with self.subTest(extra=extra), self.assertRaises(AssertionError):
                require_adapter_call(changed, caller, 'DesktopLogsScreen')

    def test_platform_cannot_redeclare_renamed_shared_body(self):
        owner = SHARED + 'about/AboutContent.kt'
        source = read(owner)
        for platform in (ANDROID, DESKTOP):
            path = platform + 'about/Renamed.kt'
            sources = {owner: source, path: '@Composable fun Adapter() { SharedAboutScreen() }'}
            require_no_copy(sources, 'SharedAboutScreen', owner)
            sources[path] = source.replace('SharedAboutScreen', 'Renamed').replace('\n', '\n  /* copy */ ')
            with self.subTest(platform=platform), self.assertRaises(AssertionError):
                require_no_copy(sources, 'SharedAboutScreen', owner)

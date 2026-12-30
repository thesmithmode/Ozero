import unittest

from test_shared_routes import ANDROID, body_span, read, require_owner, require_route
from visual_copy_guard import require_no_similar_copy


OWNER = 'shared/Screen.kt'
PLATFORM = 'platform/Screen.kt'
SHARED = '''@Composable fun SharedScreen() {
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text(title, style = headingStyle)
        Spacer(modifier = Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth()) {
            Icon(imageVector = icon, contentDescription = description)
            Text(message, style = bodyStyle, modifier = Modifier.weight(1f))
            Button(onClick = onAction) { Text(actionLabel) }
        }
        Divider(modifier = Modifier.padding(vertical = 12.dp))
        Text(footer, style = footerStyle)
    }
}'''


class VisualCopyGuard(unittest.TestCase):
    def test_platform_cannot_redeclare_owner(self):
        sources = {OWNER: SHARED, PLATFORM: SHARED.replace('16.dp', '18.dp')}
        with self.assertRaises(AssertionError):
            require_owner(sources, 'SharedScreen', OWNER)

    def test_renamed_copy_with_small_change_is_rejected(self):
        copy = SHARED.replace('SharedScreen', 'PlatformScreen').replace('16.dp', '18.dp')
        with self.assertRaises(AssertionError):
            require_no_similar_copy({OWNER: SHARED, PLATFORM: copy}, 'SharedScreen', OWNER)

    def test_legitimate_adapter_is_allowed(self):
        adapter = '@Composable fun PlatformScreen() { SharedScreen() }'
        require_no_similar_copy({OWNER: SHARED, PLATFORM: adapter}, 'SharedScreen', OWNER)

    def test_owner_file_cannot_hide_a_second_renderer(self):
        copy = SHARED.replace('SharedScreen', 'AlternativeScreen').replace('16.dp', '18.dp')
        with self.assertRaises(AssertionError):
            require_no_similar_copy({OWNER: SHARED + '\n' + copy}, 'SharedScreen', OWNER)

    def test_android_production_route_substitution_is_rejected(self):
        source = read(ANDROID + 'RootNavigationScreens.kt')
        start, end = body_span(source, 'RootNavigationGeneralScreens')
        code = source[start:end]
        changed = code.replace('AboutScreen(', 'LocalAboutScreen(', 1)
        self.assertNotEqual(code, changed)
        with self.assertRaises(AssertionError):
            require_route(source[:start] + changed + source[end:], 'RootNavigationGeneralScreens',
                          r'TopScreen\.About', 'AboutScreen')

import 'package:dsh_app/state/ui_mode_state.dart';
import 'package:dsh_app/ui/web/mode_home.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../chat/support/harness.dart';

void main() {
  for (final legacy in ['work', 'tavern', 'companion', 'unexpected']) {
    for (final ui in [null, 'native', 'web']) {
      testWidgets('old startup $legacy leaves the $ui Agent interface and its prefs intact', (tester) async {
        const legacyKey = 'app_mode.startup';
        SharedPreferences.setMockInitialValues({legacyKey: legacy, UiModeController.key: ?ui});
        await tester.pumpWidget(testApp(ModeHome(
          native: const Text('Agent'),
          web: (target) => Text('Web ${target?.toJson()}'),
        )));
        await tester.pumpAndSettle();
        final selected = find.text(ui == 'web' ? 'Web null' : 'Agent');
        expect(selected, findsOneWidget);
        expect(find.text(ui == 'web' ? 'Agent' : 'Web null'), findsNothing);
        expect(Navigator.of(tester.element(selected)).canPop(), isFalse);
        final prefs = await SharedPreferences.getInstance();
        expect(prefs.getString(legacyKey), legacy);
        expect(prefs.getString(UiModeController.key), ui);
      });
    }
  }
}

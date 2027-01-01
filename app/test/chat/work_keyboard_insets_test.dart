import 'package:dsh_app/ui/chat/chat_chrome.dart';
import 'package:dsh_app/ui/chat/composer.dart';
import 'package:dsh_app/ui/common/keyboard_motion.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

import 'support/harness.dart';

void main() {
  setUpAll(loadTestFonts);

  testWidgets('portrait IME frames move the dock without rebuilding the page or replacing the field', (tester) async {
    usePhoneView(tester);
    final height = ValueNotifier<double>(0);
    final input = TextEditingController(text: '草稿');
    addTearDown(height.dispose);
    addTearDown(input.dispose);
    var pageBuilds = 0;
    final page = Builder(
      builder: (context) {
        pageBuilds++;
        expect(ChatChrome.typingOf(context), isFalse);
        return EasedKeyboardInset(
          composer: input,
          child: Composer.withPageInsets(
            Scaffold(
              body: Align(
                alignment: Alignment.bottomCenter,
                child: Composer(controller: input, connected: true, running: false, onSend: () {}, onStop: () {}),
              ),
            ),
          ),
        );
      },
    );
    await tester.pumpWidget(
      testApp(
        ValueListenableBuilder<double>(
          valueListenable: height,
          child: page,
          builder: (context, bottom, child) => MediaQuery(
            data: MediaQuery.of(context).copyWith(viewInsets: EdgeInsets.only(bottom: bottom)),
            child: child!,
          ),
        ),
      ),
    );
    await tester.pump();
    final field = find.byType(TextField);
    final config = tester.widget<TextField>(field);
    final editable = tester.state<EditableTextState>(find.byType(EditableText));
    final builds = pageBuilds;
    final bottom = tester.getBottomLeft(find.byType(Composer)).dy;
    expect(config.maxLines, 6);
    const editing = TextEditingValue(
      text: '草稿pin',
      selection: TextSelection.collapsed(offset: 5),
      composing: TextRange(start: 2, end: 5),
    );
    input.value = editing;
    for (final inset in [60.0, 180.0, 320.0, 230.0, 100.0, 0.0]) {
      height.value = inset;
      await tester.pump(const Duration(milliseconds: 16));
      expect(tester.getBottomLeft(find.byType(Composer)).dy, closeTo(bottom - inset, 0.1));
      expect(pageBuilds, builds);
      expect(tester.widget<TextField>(field), same(config));
    }

    // A smaller viewport really does need a new line budget. Keep the same
    // editing connection and composition as the keyboard opens and closes.
    height.value = 620;
    await tester.pump();
    expect(tester.widget<TextField>(field).maxLines, inInclusiveRange(2, 5));
    height.value = 0;
    await tester.pump();
    expect(tester.widget<TextField>(field).maxLines, 6);
    expect(tester.state<EditableTextState>(find.byType(EditableText)), same(editable));
    expect(input.value, editing);
    expect(pageBuilds, builds);
  });
}

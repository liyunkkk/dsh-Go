import 'package:dsh_app/state/chat_state.dart';
import 'package:dsh_app/state/connection_state.dart';
import 'package:dsh_app/state/draft_store.dart';
import 'package:dsh_app/state/local_chat_cache.dart';
import 'package:dsh_app/state/local_chat_preview.dart';
import 'package:dsh_app/state/sessions_state.dart';
import 'package:dsh_app/ui/chat/chat_screen.dart';
import 'package:dsh_app/ui/chat/composer.dart';
import 'package:dsh_app/ui/chat/widgets/local_chat_preview.dart';
import 'package:dsh_client/dsh_client.dart';
import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'support/harness.dart';

class _Link extends Notifier<bool> {
  @override
  bool build() => false;
  void connect() => state = true;
}

void main() {
  setUp(() => SharedPreferences.setMockInitialValues({}));

  testWidgets('cold text never enters ChatState; edits survive connection and a fresh snapshot without a send', (
    tester,
  ) async {
    usePhoneView(tester);
    mockClipboard(tester);
    final link = NotifierProvider<_Link, bool>(_Link.new);
    final preview = LocalChatPreview.capture(
      at: DateTime.now(),
      sessions: [SessionSummary.fromJson({'sessionId': 's'})],
      workspaceVersion: null,
      workspaceLabel: null,
      selected: 's',
      items: const [AssistantChatItem(id: 'a1', seq: 1, text: 'Previous answer', reasoning: '')],
    );
    final harness = ChatHarness(
      session: 's',
      states: const {
        's': ChatState(syncing: true, loading: false),
        'other': ChatState(syncing: true, loading: false),
      },
    );
    await tester.pumpWidget(
      testApp(
        const ChatScreen(),
        overrides: [
          for (final override in harness.overrides)
            if (override.origin != activeConnectionProvider) override,
          activeConnectionProvider.overrideWith((ref) => AsyncData<HostConnection?>(ref.watch(link) ? fakeConnection : null)),
          localChatPreviewProvider.overrideWithValue(preview),
        ],
      ),
    );
    await pumpFrames(tester);
    final container = ProviderScope.containerOf(tester.element(find.byType(ChatScreen)));
    Composer composer() => tester.widget<Composer>(find.byType(Composer));
    expect(find.byType(LocalPreviewList), findsOneWidget);
    expect(container.read(chatProvider('s')).items, isEmpty);
    expect(composer().connected, isFalse);
    await tester.enterText(find.byType(TextField), 'offline draft');
    await tester.pump();
    container.read(currentSessionProvider.notifier).select('other');
    await pumpFrames(tester);
    expect(find.byType(LocalPreviewList), findsNothing);
    expect(composer().controller.text, isEmpty);
    container.read(currentSessionProvider.notifier).select('s');
    await pumpFrames(tester);
    expect(composer().controller.text, 'offline draft');
    container.read(link.notifier).connect();
    await pumpFrames(tester);
    expect(composer().connected, isTrue);
    expect(composer().sessionReady, isFalse);
    expect(find.byType(LocalPreviewList), findsOneWidget);
    await tester.enterText(find.byType(TextField), 'edited while syncing');
    final chat = harness.controllers['s']!;
    chat.emit(const ChatState(
      loading: false,
      items: [AssistantChatItem(id: 'a2', seq: 2, text: 'New answer', reasoning: '')],
    ));
    await pumpFrames(tester);
    expect(find.byType(LocalPreviewList), findsNothing);
    expect(composer().sessionReady, isTrue);
    expect(composer().controller.text, 'edited while syncing');
    expect(container.read(draftStoreProvider).drafts['s']?.text, 'edited while syncing');
    expect(chat.sent, isEmpty);
    expect(harness.sessions.creates, 0);
    await tester.pumpWidget(const SizedBox());
    await pumpFrames(tester);
  });
}

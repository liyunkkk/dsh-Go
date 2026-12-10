import 'package:dsh_app/state/chat_state.dart';
import 'package:dsh_app/ui/chat/widgets/approval_card.dart';
import 'package:dsh_app/ui/chat/widgets/question_card.dart';
import 'package:dsh_app/ui/speech/call/call_requests.dart';
import 'package:dsh_client/dsh_client.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

import '../chat/support/harness.dart';

void main() {
  testWidgets('in-call decisions apply only to the current Agent request; questions follow approvals', (tester) async {
    const session = 'voice-session';
    const first = ApprovalRequest(eventId: 'first', sessionId: session, toolName: 'read', callId: 'pending-tool');
    const next = ApprovalRequest(eventId: 'second', sessionId: session, toolName: 'read');
    const question = UserQuestionRequest(
      eventId: 'question',
      sessionId: session,
      questions: [UserQuestion(id: 'q', question: 'Which file?', options: [QuestionOption('README', null)])],
    );
    final chat = FakeChatController(session, const ChatState(approvals: [first], questions: [question]));
    await tester.pumpWidget(testApp(
      const Scaffold(body: CallRequests(sessionId: session)),
      overrides: [chatProvider(session).overrideWith(() => chat)],
    ));

    // Wait for the tool arguments before exposing a decision; the question cannot take its place.
    expect(find.byType(ApprovalCard), findsNothing);
    expect(find.byType(QuestionCard), findsNothing);
    await tester.pump(CallRequests.detailWait);
    await tester.pumpAndSettle();
    final oldCard = tester.widget<ApprovalCard>(find.byType(ApprovalCard));
    expect(oldCard.request, same(first));

    // The host replaces the request before the next UI frame. Buttons from the old card have no effect.
    chat.emit(const ChatState(approvals: [next], questions: [question]));
    await oldCard.onRespond(first, ApprovalDecision.allowOnce);
    expect(chat.responses, isEmpty);
    await tester.pumpAndSettle();
    final currentCard = tester.widget<ApprovalCard>(find.byType(ApprovalCard));
    expect(currentCard.request, same(next));
    await currentCard.onRespond(next, ApprovalDecision.reject);
    expect(chat.responses, [(next, ApprovalDecision.reject)]);

    chat.emit(const ChatState(questions: [question]));
    await tester.pumpAndSettle();
    expect(find.byType(ApprovalCard), findsNothing);
    final questionCard = tester.widget<QuestionCard>(find.byType(QuestionCard));
    expect(questionCard.request, same(question));
    await questionCard.onAnswer(question, const [QuestionAnswer('q', selected: ['README'])]);
    expect(chat.answers.single.$1, same(question));
    expect(chat.answers.single.$2.single.selected, ['README']);
  });
}

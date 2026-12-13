// Chat approvals and questions can be answered without hanging up the call.

import 'dart:async';
import 'dart:math' as math;

import 'package:dsh_client/dsh_client.dart';
import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../state/chat_state.dart';
import '../../chat/tool_view.dart';
import '../../chat/widgets/approval_card.dart';
import '../../chat/widgets/question_card.dart';
import '../../theme/motion.dart';

/// An approval comes first. A tool approval waits for its command or path
/// before it can be allowed, up to [detailWait]; after that it shows what
/// the request itself says, as the main chat does.
class CallRequests extends ConsumerStatefulWidget {
  const CallRequests({super.key, required this.sessionId});

  final String sessionId;

  /// How long an approval waits for its tool call to show up.
  static const detailWait = Duration(seconds: 3);

  @override
  ConsumerState<CallRequests> createState() => _CallRequestsState();
}

class _CallRequestsState extends ConsumerState<CallRequests> {
  /// The approval whose details didn't come in time: shown without them.
  String? _waitedFor;
  Timer? _wait;

  /// The approval [_wait] is counting for.
  String? _waitingFor;

  bool _pending(ApprovalRequest request) {
    if (!mounted) {
      return false;
    }
    final current = ref.read(chatProvider(widget.sessionId)).openApproval;
    return current != null && current.eventId == request.eventId && current.callId == request.callId;
  }

  Future<void> _respond(ApprovalRequest request, ApprovalDecision decision) async {
    // The desktop may already have answered since this card was drawn.
    if (_pending(request)) {
      await ref.read(chatProvider(widget.sessionId).notifier).respond(request, decision);
    }
  }

  Future<void> _allowAll(ApprovalRequest request) async {
    if (_pending(request)) {
      await ref.read(chatProvider(widget.sessionId).notifier).allowAll(request);
    }
  }

  @override
  void dispose() {
    _wait?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final asking = ref.watch(
      chatProvider(widget.sessionId).select((s) {
        final approval = s.openApproval;
        return (
          approval: approval,
          tool: approval == null ? null : _toolFor(s.items, approval),
          question: s.questions.firstOrNull,
          autoApprove: s.autoApprove,
        );
      }),
    );
    final chat = ref.read(chatProvider(widget.sessionId).notifier);
    final approval = asking.approval;
    final question = asking.question;
    final tool = asking.tool;
    // Details still on their way: nothing to allow yet.
    final waiting =
        approval != null &&
        approval.callId != null &&
        (tool == null || tool.status == ToolStatus.streaming) &&
        _waitedFor != approval.eventId;
    if (waiting && _waitingFor != approval.eventId) {
      _wait?.cancel();
      final id = _waitingFor = approval.eventId;
      _wait = Timer(CallRequests.detailWait, () {
        if (mounted) setState(() => _waitedFor = id);
      });
    } else if (!waiting) {
      _wait?.cancel();
      _wait = null;
      _waitingFor = null;
    }
    Widget? card;
    if (approval != null && !waiting) {
      card = ApprovalCard(
        key: ValueKey('approval-${approval.eventId}'),
        request: approval,
        view: tool == null ? null : ToolView.of(tool),
        onRespond: _respond,
        // Already trusting the whole conversation: nothing wider to offer.
        onAllowAll: asking.autoApprove ? null : _allowAll,
      );
    } else if (approval == null && question != null) {
      card = QuestionCard(
        key: ValueKey('question-${question.eventId}'),
        request: question,
        onAnswer: (request, answers) => chat.answer(request, answers),
        onReject: chat.rejectQuestion,
      );
    }
    return AnimatedSwitcher(
      duration: AppMotion.of(context, AppMotion.standard),
      switchInCurve: AppMotion.enter,
      switchOutCurve: AppMotion.exit,
      transitionBuilder: (child, animation) => FadeTransition(
        opacity: animation,
        child: SizeTransition(sizeFactor: animation, alignment: Alignment.bottomCenter, child: child),
      ),
      child: card == null
          ? const SizedBox(key: ValueKey('nothing'), width: double.infinity)
          : Padding(
              key: card.key,
              padding: const EdgeInsets.only(bottom: 8),
              child: ConstrainedBox(
                // A long command or plan scrolls without covering the call controls.
                constraints: BoxConstraints(maxHeight: _roomFor(context)),
                child: SingleChildScrollView(child: card),
              ),
            ),
    );
  }

  /// Leave room for the call controls on a short screen.
  static double _roomFor(BuildContext context) {
    final media = MediaQuery.of(context);
    final left = media.size.height - media.viewInsets.bottom - media.padding.top - 260;
    return left.clamp(140.0, math.max(140.0, media.size.height * 0.5));
  }

  /// The tool call the approval is about: its command or path is the card's body.
  static ToolChatItem? _toolFor(List<ChatItem> items, ApprovalRequest request) {
    for (final item in items.reversed) {
      if (item is! ToolChatItem) continue;
      if (item.pendingApproval?.eventId == request.eventId ||
          (request.callId != null && item.callId == request.callId)) {
        return item;
      }
    }
    return null;
  }
}

import 'dart:async';

import 'package:dsh_app/notify/chat_alerts.dart';
import 'package:dsh_app/state/hosts_state.dart';
import 'package:dsh_client/dsh_client.dart';
import 'package:flutter_test/flutter_test.dart';

import '../support/session_mux_host.dart';
import 'support.dart' show outcome, session, settle;

class _Source extends DshAlertSource {
  _Source(super.client);
  List<SessionSummary> sessions = [session('root'), session('child', parent: 'root')];
  Future<TurnOutcome?> Function() readTurn = () async => null;

  @override
  Future<List<SessionSummary>> listSessions() async => sessions;
  @override
  Future<TurnOutcome?> lastTurn(String sessionId) => readTurn();
  @override
  Future<ToolCallPart?> approvalCall(ApprovalRequest request) async => null;
}

void main() {
  late SessionMuxHost host;
  late DshClient client;
  late _Source source;
  late HostAlertTracker tracker;
  late List<ChatAlert> alerts, replayed;
  late List<(HostRef, String, String)> withdrawn;

  setUp(() async {
    host = await SessionMuxHost.start();
    addTearDown(host.close);
    client = await host.connect();
    source = _Source(client);
    alerts = [];
    replayed = [];
    withdrawn = [];
    tracker = HostAlertTracker(
      host: HostRef.local,
      source: source,
      onAlert: alerts.add,
      onReannounce: replayed.add,
      onWithdraw: (host, id, key) => withdrawn.add((host, id, key)),
      onSessionGone: (_, _) {},
      announceDelay: Duration.zero,
    )..start();
    addTearDown(tracker.dispose);
    await settle();
  });

  Future<void> approval() async {
    final received = client.mux.hostEventReceipts.firstWhere((r) => r.event is ApprovalRequestedEvent);
    host.event({
      'type': 'waterfall', 'event': 'approval/request', 'eventId': 'request-1', 'agentId': 'child',
      'request': {'toolName': 'read', 'callId': 'call-1', 'reason': 'Inspect notes'},
    });
    await received;
    await settle();
  }

  test('an approval opens the root chat; reconnect and cancellation invalidate the old buttons', () async {
    await approval();
    final alert = alerts.single;
    expect((alert.host, alert.sessionId, alert.eventId), (HostRef.local, 'root', 'request-1'));
    expect(alert.canApprove, isFalse, reason: 'no matching tool arguments');
    expect(tracker.approvalFor('request-1'), isNull);
    final before = tracker.requestScope('request-1');
    expect(before, isNotNull);
    expect(tracker.petRequestMatches('request-1', 'root', alert.petToken!), isTrue);

    client.mux.reconnect();
    expect(tracker.requestScope('request-1'), isNull);
    expect(tracker.petRequestMatches('request-1', 'root', alert.petToken!), isFalse);
    await client.mux.ready();
    await approval();
    expect(alerts, hasLength(1));
    expect(replayed.single.sessionId, 'root');
    expect(tracker.requestScope('request-1'), isNot(same(before)));
    expect(tracker.petRequestMatches('request-1', 'root', replayed.single.petToken!), isTrue);
    expect(tracker.petRequestMatches('request-1', 'root', alert.petToken!), isFalse);

    final cancelled = client.mux.hostEventReceipts.firstWhere((r) => r.event is HostRequestCancelledEvent);
    client.mux.resolvePendingRequest('request-1');
    await cancelled;
    await settle();
    expect(withdrawn, [(HostRef.local, 'root', 'request-1')]);
    expect(tracker.requestScope('request-1'), isNull);
    expect(tracker.pendingAlerts, isEmpty);
  });

  test('an idle history read from an earlier mux cannot alert the next Agent session', () async {
    final started = Completer<void>(), tail = Completer<TurnOutcome?>();
    source.readTurn = () {
      started.complete();
      return tail.future;
    };
    await host.status(client, session: 'root', running: true);
    await host.status(client, session: 'root');
    await started.future;
    source.sessions = [];
    client.mux.reconnect();
    await client.mux.ready();
    tail.complete(outcome(12, 'completed', reply: 'stale reply'));
    await settle();
    expect(alerts, isEmpty);

    source.readTurn = () async => outcome(13, 'completed', reply: 'current reply');
    for (var repeat = 0; repeat < 2; repeat++) {
      await host.status(client, session: 'now', running: true);
      await host.status(client, session: 'now');
      await settle();
    }
    expect((alerts.single.sessionId, alerts.single.kind, alerts.single.reply), ('now', AlertKind.done, 'current reply'));
  });
}

import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:dsh_app/remote/secret_store.dart';
import 'package:dsh_app/runtime/runtime_bridge.dart';
import 'package:dsh_app/runtime/runtime_state.dart';
import 'package:dsh_app/state/account_state.dart';
import 'package:dsh_app/state/connection_state.dart';
import 'package:dsh_app/state/drawer_view_state.dart';
import 'package:dsh_app/state/hosts_state.dart';
import 'package:dsh_app/state/local_chat_cache.dart';
import 'package:dsh_app/state/read_list_cache.dart';
import 'package:dsh_app/state/read_list_epoch.dart';
import 'package:dsh_app/state/read_list_identity.dart';
import 'package:dsh_app/state/sessions_state.dart';
import 'package:dsh_app/state/workspaces_state.dart';
import 'package:dsh_client/dsh_client.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

class _PreviewCache extends LocalChatCache {
  _PreviewCache(this.sample) : super(MemorySecretStore());
  final LocalChatPreview sample;
  String? firstScope;

  @override
  Future<LocalChatPreview?> read(String scope, DateTime now, Duration ttl) async {
    firstScope ??= scope;
    return scope == firstScope ? sample : null;
  }
}

class _Runtime extends LocalRuntimeController {
  @override
  LocalRuntimeState build() => _starting('first');

  LocalRuntimeState _starting(String container) => LocalRuntimeState(
    loaded: true,
    status: RuntimeStatus(
      phase: RuntimePhase.starting,
      droidspacesOnly: true,
      droidspacesContainerName: container,
      installedVersion: 'test',
    ),
  );

  void switchTo(String container) => state = _starting(container);
}

class _Prefs extends WorkspacePrefsController {
  @override
  WorkspacePrefs build() => const WorkspacePrefs(loaded: true, selected: 'project');

  void show(String id) => state = WorkspacePrefs(loaded: true, selected: id);
}

void main() {
  final at = DateTime.utc(2026, 10, 20);
  const ttl = Duration(hours: 1);
  late Directory root;
  late MemorySecretStore secrets;
  LocalChatCache open() => LocalChatCache(secrets, root: () async => root);
  final sample = LocalChatPreview.capture(
    at: at,
    sessions: [
      SessionSummary.fromJson({'sessionId': 'private', 'private': true}),
      SessionSummary.fromJson({'sessionId': 'child', 'origin': 'subagent'}),
      SessionSummary.fromJson({'sessionId': 'chat', 'running': true, 'cwd': '/hidden'}).copyWith(
        projections: const SessionProjections(10, {'title': 'Cached title', 'permissions': 'hidden'}),
      ),
    ],
    workspaceVersion: 'version',
    workspaceLabel: 'Project',
    selected: 'chat',
    items: [
      UserChatItem(seq: 1, time: at, sourceKind: 'system', text: 'hidden', images: const [], files: const []),
      UserChatItem(seq: 2, time: at, text: 'Cached question', images: const [], files: const []),
      const AssistantChatItem(id: 'a3', seq: 3, text: 'Cached answer', reasoning: 'hidden'),
      const AssistantChatItem(id: 'd4', text: 'hidden', reasoning: '', streaming: true),
    ],
  );

  setUp(() async {
    root = await Directory.systemTemp.createTemp('local-preview-');
    secrets = MemorySecretStore();
  });
  tearDown(() async {
    await root.delete(recursive: true);
  });

  test('only the exact local container and workspace get a read-only drawer, never a live inventory', () async {
    SharedPreferences.setMockInitialValues({});
    final runtime = _Runtime();
    final prefs = _Prefs();
    final lists = ReadListCache(now: () => at, sessionTtl: ttl);
    addTearDown(lists.close);
    final container = ProviderContainer.test(overrides: [
      activeConnectionProvider.overrideWithValue(const AsyncData(null)),
      localRuntimeProvider.overrideWith(() => runtime),
      accountProvider.overrideWithBuild((_, _) => const AccountState()),
      workspacePrefsProvider.overrideWith(() => prefs),
      readListIdentityProvider.overrideWithValue(null),
      readListCacheProvider.overrideWithValue(lists),
      localChatCacheProvider.overrideWithValue(_PreviewCache(sample)),
    ]);
    await container.read(activeHostProvider.notifier).ready;
    final drawer = container.listen(drawerScopeProvider, (_, _) {});
    await container.read(sessionsProvider.future);
    await container.pump();
    expect(drawer.read()?.readOnly, isTrue);
    expect(drawer.read()?.sessions.single.sessionId, 'chat');
    expect(container.read(sessionsProvider).requireValue, isEmpty);
    prefs.show('another');
    expect(drawer.read(), isNull, reason: 'never retain an old AsyncLoading value');
    await container.pump();
    expect(drawer.read(), isNull);
    // Pump drains the current invalidation, not the async host-ready and disk-read
    // futures started by that invalidation. Observe the actual drawer publication.
    final restored = Completer<void>();
    final watch = container.listen(drawerScopeProvider, (_, next) {
      if (next?.readOnly == true && !restored.isCompleted) restored.complete();
    });
    prefs.show('project');
    await restored.future.timeout(const Duration(seconds: 5));
    watch.close();
    await container.pump();
    expect(drawer.read()?.readOnly, isTrue);
    expect(drawer.read()?.sessions.single.sessionId, 'chat');
    runtime.switchTo('second');
    expect(drawer.read(), isNull);
    await container.pump();
    expect(drawer.read(), isNull);
    container.read(activeHostProvider.notifier).select(const HostRef.relay('elsewhere'));
    expect(drawer.read(), isNull);
  });

  test('cold read authenticates the exact scope, expires and preserves only the display projection', () async {
    await open().save('profile/workspace', sample);
    final file = await root.list().single as File;
    final bytes = await file.readAsBytes();
    expect(bytes.length, lessThanOrEqualTo(LocalChatCache.maxBytes));
    expect(latin1.decode(bytes), isNot(contains('Cached')));
    final restored = await open().read('profile/workspace', at, ttl);
    expect(restored?.sessionId, 'chat');
    expect(restored!.rows.sessions.single.title, 'Cached title');
    expect(restored.rows.sessions.single.running, isFalse);
    expect(jsonEncode(restored.rows.toJson()), isNot(contains('hidden')));
    expect(restored.lines, [(user: true, text: 'Cached question'), (user: false, text: 'Cached answer')]);
    expect(await open().read('profile/another', at, ttl), isNull);
    expect(await open().read('other/workspace', at, ttl), isNull);
    expect(await open().read('profile/workspace', at.add(ttl), ttl), isNull);
    expect(await open().read('profile/workspace', at.subtract(ttl), ttl), isNull);
    bytes.last ^= 1;
    await file.writeAsBytes(bytes);
    expect(await open().read('profile/workspace', at, ttl), isNull);
  });

  test('bounds apply before persistence, including UTF-16 and session membership', () {
    LocalChatPreview capture(String selected) => LocalChatPreview.capture(
      at: at,
      sessions: [for (var i = 0; i < 70; i++) SessionSummary.fromJson({'sessionId': '$i'})],
      workspaceVersion: null,
      workspaceLabel: null,
      selected: selected,
      items: [
        for (var i = 0; i < 20; i++) AssistantChatItem(id: 'a$i', seq: i, text: 'a' * 900, reasoning: ''),
      ],
    );
    final preview = capture('0');
    expect(preview.rows.sessions, hasLength(LocalChatPreview.maxRows));
    expect(preview.lines.length, lessThanOrEqualTo(LocalChatPreview.maxLines));
    expect(preview.lines.map((line) => line.text).join().length, lessThanOrEqualTo(LocalChatPreview.maxUnits));
    expect(capture('65').sessionId, '65');
    expect(capture('elsewhere').lines, isEmpty);
  });

  test('an unavailable device key and a clear racing a write never restore the previous text', () async {
    final cache = open();
    await cache.save('profile', sample);
    final other = LocalChatCache(MemorySecretStore(), root: () async => root);
    expect(await other.read('profile', at, ttl), isNull);
    await Future.wait([cache.save('profile', sample), cache.clear()]);
    expect(await root.list().isEmpty, isTrue);
    expect(secrets.values, isEmpty);
    expect(await open().read('profile', at, ttl), isNull);
  });

  test('credential epoch immediately revokes display before the next asynchronous read', () async {
    await open().save('profile', sample);
    final cache = open();
    final container = ProviderContainer.test(overrides: [localChatCacheProvider.overrideWithValue(cache)]);
    container.read(localChatCacheProvider);
    final pending = cache.read('profile', at, ttl);
    container.read(readListCredentialEpochProvider.notifier).advance();
    expect(cache.cold, isFalse);
    expect(await pending, isNull);
    await cache.clear();
    expect(await open().read('profile', at, ttl), isNull);
  });
}

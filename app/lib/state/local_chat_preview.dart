import 'dart:async';

import 'package:dsh_client/dsh_client.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../runtime/runtime_bridge.dart';
import '../runtime/runtime_state.dart';
import 'account_state.dart';
import 'chat_state.dart';
import 'drawer_view_state.dart';
import 'hosts_state.dart';
import 'local_chat_cache.dart';
import 'read_list_cache.dart';
import 'read_list_epoch.dart';
import 'read_list_identity.dart';
import 'sessions_state.dart';
import 'workspaces_state.dart';

/// The cold view isn't a ReadListIdentity. It never proves a login or supplies
/// a live client. Only a local, non-account profile can create this file.
final _scopeProvider = Provider.autoDispose<String?>((ref) {
  final host = ref.watch(activeHostProvider);
  if (!host.isLocal) return null;
  final root = ref.watch(droidspacesRootProvider);
  if (root == null) return null;
  final runtime = ref.watch(localRuntimeProvider);
  final status = runtime.status;
  if (!runtime.loaded ||
      !runtime.available ||
      status.inSafeMode ||
      status.rootMaintenanceEnabled ||
      status.phase == RuntimePhase.notInstalled ||
      status.phase == RuntimePhase.installing ||
      status.installedVersion?.isNotEmpty != true ||
      status.droidspacesContainerName.isEmpty) {
    return null;
  }
  final prefs = ref.watch(workspacePrefsProvider);
  if (!prefs.loaded || (prefs.selected?.length ?? 0) > 256) return null;
  return ReadListIdentity.of([
    'local-preview-v1',
    host.id,
    root,
    status.installedVersion,
    status.mode.name,
    prefs.byProject,
    prefs.selected,
  ]).digest;
});

final _coldReadProvider = FutureProvider.autoDispose<LocalChatPreview?>((ref) async {
  final scope = ref.watch(_scopeProvider);
  if (scope == null || ref.watch(readListCredentialEpochProvider) != 0) return null;
  final cache = ref.watch(localChatCacheProvider);
  final lists = ref.watch(readListCacheProvider);
  // ActiveHost starts at a default before restoring a saved remote selection.
  await ref.read(activeHostProvider.notifier).ready;
  if (!ref.mounted) return null;
  final preview = await cache.read(scope, lists.now(), lists.sessionTtl);
  if (!ref.mounted || preview == null) return null;
  final remaining = preview.at.add(lists.sessionTtl).difference(lists.now());
  if (remaining <= Duration.zero) return null;
  final timer = Timer(remaining, ref.invalidateSelf);
  ref.onDispose(timer.cancel);
  return preview;
}, retry: (_, _) => null);

final localChatPreviewProvider = Provider.autoDispose<LocalChatPreview?>((ref) {
  final read = ref.watch(_coldReadProvider);
  // AsyncLoading can retain the previous host's value during a switch.
  final preview = read.isLoading ? null : read.asData?.value;
  if (preview == null || !ref.watch(localChatCacheProvider).cold) return null;
  final phase = ref.watch(accountProvider.select((s) => s.phase));
  if (phase == AccountPhase.signedIn || phase == AccountPhase.signingIn) return null;
  final registry = ref.watch(workspacesProvider);
  final filter = ref.watch(workspacePrefsProvider).filterId;
  if (preview.rows.scoped != (filter != null)) return null;
  if (registry.ready) {
    final workspace = registry.byId(filter);
    if (filter != null && (workspace == null || readWorkspaceVersion(workspace) != preview.rows.workspaceVersion)) {
      return null;
    }
    if (preview.rows.sessions.any((s) => registry.archivedSessionIds.contains(s.sessionId))) return null;
  }
  final live = ref.watch(readListLiveConnectionProvider);
  if (live != null) {
    final list = ref.watch(sessionsProvider);
    final rows = list.asData?.value;
    if (!list.isLoading &&
        rows != null &&
        ref.watch(readListCacheProvider).current(rows, ref.watch(readListIdentityProvider), live.client) &&
        preview.rows.sessions.any((old) => !rows.any((row) => row.sessionId == old.sessionId))) {
      return null;
    }
  }
  return preview;
});

/// Keep this separate from the stream renderer: no per-token projection,
/// account query, extra history request, or write while the reply streams.
final localChatRecorderProvider = Provider.autoDispose<void>((ref) {
  final scope = ref.watch(_scopeProvider);
  if (scope == null || ref.watch(readListCredentialEpochProvider) != 0) return;
  final connection = ref.watch(readListLiveConnectionProvider);
  if (connection == null || !connection.isLocal) return;
  final identity = ref.watch(readListIdentityProvider);
  if (identity == null) return;
  final phase = ref.watch(accountProvider.select((s) => s.phase));
  if (phase != AccountPhase.signedOut && phase != AccountPhase.unsupported) return;
  final drawer = ref.watch(drawerScopeProvider);
  if (drawer == null || drawer.readOnly) return;
  final registry = ref.watch(workspacesProvider);
  final lists = ref.watch(readListCacheProvider);
  final list = ref.watch(sessionsProvider).asData?.value;
  final source = lists.origin(list);
  if (list == null ||
      source == null ||
      !source.confirmed ||
      !registry.ready ||
      !lists.current(list, identity, connection.client) ||
      !lists.current(registry, identity, connection.client)) {
    return;
  }
  final workspace = registry.byId(ref.watch(workspacePrefsProvider).filterId);
  final version = workspace == null ? null : readWorkspaceVersion(workspace);
  if (drawer.scoped != (version != null) || (drawer.workspaceLabel?.length ?? 0) > 512) return;
  final selected = ref.watch(currentSessionProvider);
  final visibleId = selected != null && drawer.sessions.any((s) => s.sessionId == selected) ? selected : null;
  if (visibleId != null) {
    final settled = ref.watch(chatProvider(visibleId).select((s) => s.controlReady && !s.running && !s.loading));
    if (!settled) return;
  }
  final cache = ref.watch(localChatCacheProvider);
  final timer = Timer(const Duration(milliseconds: 600), () {
    if (!ref.mounted || !lists.now().isBefore(source.at.add(lists.sessionTtl))) return;
    var items = const <ChatItem>[];
    if (visibleId != null) {
      final snapshot = ref.read(chatProvider(visibleId).notifier).followSnapshot;
      if (snapshot == null || snapshot.header.id != visibleId) return;
      items = ref.read(chatProvider(visibleId)).items;
    }
    final preview = LocalChatPreview.capture(
      at: source.at,
      sessions: drawer.sessions,
      workspaceVersion: version,
      workspaceLabel: drawer.workspaceLabel,
      selected: selected,
      items: items,
    );
    unawaited(cache.save(scope, preview));
  });
  ref.onDispose(timer.cancel);
});

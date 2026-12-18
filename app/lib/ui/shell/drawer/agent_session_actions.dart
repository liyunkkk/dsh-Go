// What can be done to one of an external agent's saved sessions on the Host:
// a long press on a row (the drawer's list, the history sheet). What the Host
// offers is what the backend can do: `delete` (gone for good) or `archive`
// (hidden as the backend allows). A backend with neither, and an older Host
// that does not say, offer nothing: permanent deletion is never shown for a
// session the Host cannot remove.

import 'dart:async';

import 'package:dsh_client/dsh_client.dart';
import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../l10n/l10n.dart';
import '../../../state/agent_backend_state.dart';
import '../../../state/workspaces_state.dart';
import '../../common/app_dialog.dart';
import '../../common/app_sheet.dart';
import '../../theme/app_icons.dart';
import 'agent_session_list.dart';

/// What the active Host can do to [backend]'s saved sessions: `delete`,
/// `archive`, or null (nothing to offer).
String? agentSessionDeleteAction(WidgetRef ref) {
  final backend = ref.read(activeAgentBackendProvider);
  if (backend == null) return null;
  return ref.read(agentBackendsProvider).value?.backends.where((b) => b.id == backend).firstOrNull?.deleteAction;
}

/// [agentSessionDeleteAction] for a build: the rows are drawn again when the
/// Host's answer arrives, so an action is never missing for a list still
/// waiting for it.
String? watchAgentSessionDeleteAction(WidgetRef ref) {
  final backend = ref.watch(activeAgentBackendProvider);
  if (backend == null) return null;
  return ref.watch(
    agentBackendsProvider.select(
      (snapshot) => snapshot.value?.backends.where((b) => b.id == backend).firstOrNull?.deleteAction,
    ),
  );
}

/// The row's actions for [session]; nothing where the Host offers none.
Future<void> showAgentSessionActions(BuildContext context, WidgetRef ref, AgentSessionSummary session) async {
  final action = agentSessionDeleteAction(ref);
  if (action == null) return;
  final l10n = context.l10n;
  final title = session.title.isEmpty ? l10n.commonNewChat : session.title;
  final permanent = action == 'delete';
  final chosen = await showAppSheet<String>(
    context,
    isScrollControlled: true,
    builder: (sheet) => SafeArea(
      top: false,
      child: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            SheetHeader(title),
            SheetGroup(
              children: [
                ListTile(
                  key: const ValueKey('agent-session-action'),
                  leading: Icon(permanent ? AppIcons.delete : AppIcons.archive),
                  title: Text(permanent ? l10n.shellDeletePermanently : l10n.shellArchive),
                  subtitle: Text(permanent ? l10n.shellDeleteNoUndo : l10n.agentSessionArchiveHint),
                  onTap: () => Navigator.pop(sheet, action),
                ),
              ],
            ),
            const SizedBox(height: 12),
          ],
        ),
      ),
    ),
  );
  if (chosen == null || !context.mounted) return;
  final confirmed = await showAppDialog<bool>(
    context: context,
    builder: (dialog) => AlertDialog(
      key: const ValueKey('agent-session-action-confirmation'),
      title: Text(permanent ? l10n.shellDeleteChatConfirmation(title) : l10n.agentSessionArchiveConfirm(title)),
      content: SingleChildScrollView(
        child: Text(permanent ? l10n.agentSessionDeleteWarning : l10n.agentSessionArchiveWarning),
      ),
      actions: [
        TextButton(onPressed: () => Navigator.pop(dialog, false), child: Text(l10n.commonCancel)),
        FilledButton(
          key: const ValueKey('agent-session-action-confirm'),
          style: permanent ? FilledButton.styleFrom(backgroundColor: Theme.of(dialog).colorScheme.error) : null,
          onPressed: () => Navigator.pop(dialog, true),
          child: Text(permanent ? l10n.shellDeletePermanently : l10n.shellArchive),
        ),
      ],
    ),
  );
  if (confirmed != true || !context.mounted) return;
  final messenger = ScaffoldMessenger.maybeOf(context);
  try {
    final deletion = await ref.read(agentChatProvider.notifier).deleteSession(session);
    // Every list in hand loses the row at once; the Host's own list follows.
    final workspace = ref.read(selectedWorkspaceProvider)?.path;
    for (final cwd in <String?>{null, workspace}) {
      final list = ref.read(agentSessionsProvider(cwd).notifier);
      list.remove(session.id);
      unawaited(list.refresh());
    }
    messenger?.showSnackBar(
      SnackBar(content: Text(deletion.action == 'delete' ? l10n.agentSessionDeleted : l10n.shellArchived)),
    );
  } catch (error) {
    if (!context.mounted) return;
    messenger?.showSnackBar(SnackBar(content: Text(agentSessionActionFailureText(context, error))));
  }
}

/// Why the Host would not do it, in the user's words; the Host's own where the
/// App has none.
String agentSessionActionFailureText(BuildContext context, Object error) => switch (error) {
  DshRemoteException(:final code) when code.endsWith('/unsupported') => context.l10n.agentSessionDeleteUnsupported,
  DshRemoteException(:final message) when message.isNotEmpty => message,
  _ => context.l10n.agentSessionDeleteFailed,
};

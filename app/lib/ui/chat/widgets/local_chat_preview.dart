import 'package:flutter/material.dart';

import '../../../l10n/l10n.dart';
import '../../../state/local_chat_cache.dart';
import '../empty_state.dart' show ChatIdleAction;

/// Plain text only. A cached reply must never load media, execute a widget,
/// offer a retry, or participate in the live transcript's selection/scroll.
class LocalPreviewList extends StatelessWidget {
  const LocalPreviewList({super.key, required this.preview, required this.connected, this.idle});

  final LocalChatPreview preview;
  final bool connected;
  final ChatIdleAction? idle;

  @override
  Widget build(BuildContext context) {
    final l10n = context.l10n;
    final theme = Theme.of(context);
    return ListView.builder(
      reverse: true,
      primary: false,
      padding: const EdgeInsets.symmetric(horizontal: 22, vertical: 12),
      itemCount: preview.lines.length + 1,
      itemBuilder: (context, index) {
        if (index == 0) {
          return Column(
            children: [
              Text(connected ? l10n.readListUpdating : l10n.readListOffline, style: theme.textTheme.labelMedium),
              if (idle?.label != null && idle?.onTap != null)
                TextButton(onPressed: idle!.onTap, child: Text(idle!.label!)),
            ],
          );
        }
        final line = preview.lines[preview.lines.length - index];
        return Padding(
          padding: const EdgeInsets.symmetric(vertical: 10),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                line.user ? l10n.viewShareYou : l10n.backupOfflineAssistant,
                style: theme.textTheme.labelMedium?.copyWith(
                  color: line.user ? theme.colorScheme.primary : theme.colorScheme.onSurfaceVariant,
                ),
              ),
              const SizedBox(height: 6),
              SelectableText(line.text, style: theme.textTheme.bodyLarge),
            ],
          ),
        );
      },
    );
  }
}

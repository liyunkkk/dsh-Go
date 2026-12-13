import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../feel/feel.dart';
import '../../l10n/l10n.dart';
import '../../state/easter_egg_state.dart';
import '../../state/stargazer_verify_state.dart';
import '../../state/workshop_account_state.dart';
import '../theme/app_icons.dart';
import '../theme/theme.dart';
import '../workshop/workshop_sign_in.dart' show showGitHubSignInSheet;
import '../common/app_sheet.dart' show SheetGroup;
import 'settings_widgets.dart' show SettingsTile;
import 'voxel_badge.dart';

String formatStargazerDate(int utcMs) {
  final dt = DateTime.fromMillisecondsSinceEpoch(utcMs, isUtc: true).toLocal();
  final y = dt.year.toString().padLeft(4, '0');
  final m = dt.month.toString().padLeft(2, '0');
  final d = dt.day.toString().padLeft(2, '0');
  return '$y.$m.$d';
}

/// Quiet, understated version + star indicator on the Settings Hub's About row.
class StargazerHubPill extends StatelessWidget {
  const StargazerHubPill({super.key, required this.version});

  final String version;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final dark = theme.brightness == Brightness.dark;
    final starColor = dark ? const Color(0xFFEAB308) : const Color(0xFFB45309);
    return Row(
      key: const ValueKey('settings-hub-stargazer-pill'),
      mainAxisSize: MainAxisSize.min,
      children: [
        Icon(AppIcons.favoriteActive, size: 13, color: starColor),
        const SizedBox(width: 5),
        Text(version, style: AppType.tabular(theme.textTheme.bodyMedium!)),
      ],
    );
  }
}

/// Compact 3D Voxel Tag thumbnail for the Keepsake Cabinet row.
class StargazerMedallion extends StatelessWidget {
  const StargazerMedallion({
    super.key,
    this.size = 50,
    required this.lit,
    this.handle = 'STAR',
    this.year = '2026',
  });

  final double size;
  final bool lit;
  final String handle;
  final String year;

  @override
  Widget build(BuildContext context) => VoxelTagView(
    size: size,
    lit: lit,
    yaw: -0.36,
    pitch: 0.14,
    handle: handle,
    year: year,
    showShadow: false,
  );
}

/// Verify a public Star with the existing Workshop GitHub account. No registry is involved.
class StargazerPlaqueCard extends ConsumerWidget {
  const StargazerPlaqueCard({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final l10n = context.l10n;
    final record = ref.watch(easterEggProvider.select((s) => s.stargazer));
    final status = ref.watch(stargazerVerifyProvider);
    final restoring = ref.watch(workshopAccountProvider.select((s) => s.phase == WorkshopAccountPhase.restoring));
    final checking = status.phase == StargazerVerifyPhase.checking || restoring;
    final subtitle = record != null
        ? '${l10n.stargazerBadgeDesc(record.login)} · ${formatStargazerDate(record.starredAtMs)}'
        : switch (status.phase) {
            StargazerVerifyPhase.checking => l10n.stargazerChecking(status.checkedLogin ?? 'GitHub'),
            StargazerVerifyPhase.notStarred => l10n.stargazerNotYetStarred(status.checkedLogin ?? 'GitHub'),
            StargazerVerifyPhase.networkError => l10n.stargazerNetworkError,
            StargazerVerifyPhase.unconfigured => l10n.stargazerUnconfigured,
            _ => l10n.stargazerSignInLead,
          };
    return SheetGroup(
      margin: const EdgeInsets.fromLTRB(16, 4, 16, 20),
      children: [
        SettingsTile(
          key: const ValueKey('stargazer-plaque-card'),
          icon: AppIcons.favoriteActive,
          title: record == null ? l10n.stargazerSignInTitle : l10n.stargazerBadgeTitle,
          subtitle: subtitle,
          onTap: record != null || checking ? null : () => unawaited(_verify(context, ref)),
        ),
      ],
    );
  }

  Future<void> _verify(BuildContext context, WidgetRef ref) async {
    if (ref.read(workshopAccountProvider).phase != WorkshopAccountPhase.signedIn) {
      final l10n = context.l10n;
      await showGitHubSignInSheet(context, account: workshopAccountProvider,
          title: l10n.stargazerSignInTitle, lead: l10n.stargazerSignInLead);
      if (!context.mounted || ref.read(workshopAccountProvider).phase != WorkshopAccountPhase.signedIn) return;
    }
    final verified = await ref.read(stargazerVerifyProvider.notifier).verifySignedInAccount();
    if (context.mounted && verified) Feel.moment(Haptic.launch, Cue.done);
  }
}

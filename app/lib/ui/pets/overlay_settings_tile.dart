// 宠物设置's 「App 外显示」 group (docs/design/pets.md §2.7, §6.4, §8): the
// switch, 有事时显示 / 一直显示, 闲着时变淡, 「未授权」 with a way back to the permission,
// the restricted-settings guide on Android 13+, and 今天不再显示. Mounted by
// `PetSettingsPage`.

import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../l10n/l10n.dart';
import '../../pets/overlay_channel.dart';
import '../../pets/pet_prefs.dart';
import '../common/expand_reveal.dart';
import '../common/risk_notice.dart';
import '../phone/restricted_settings_guide.dart';
import '../settings/settings_widgets.dart';
import '../theme/app_icons.dart';
import 'pet_app_shortcuts.dart';

/// 「App 外显示」. Nothing without the native side (tests, desktop).
class PetOverlaySettingsSection extends ConsumerStatefulWidget {
  const PetOverlaySettingsSection({super.key});

  @override
  ConsumerState<PetOverlaySettingsSection> createState() => _PetOverlaySettingsSectionState();
}

class _PetOverlaySettingsSectionState extends ConsumerState<PetOverlaySettingsSection> {
  late final AppLifecycleListener _lifecycle;
  int? _previewOpacity;

  static int _percent(double value) => 5 + (value * 95).round();

  @override
  void initState() {
    super.initState();
    // Back from system settings: check for real (the switch there may lie).
    _lifecycle = AppLifecycleListener(onResume: () => unawaited(ref.read(petOverlayProvider.notifier).refresh()));
  }

  @override
  void dispose() {
    _lifecycle.dispose();
    super.dispose();
  }

  /// On; a permission still to grant is said first, then system settings.
  Future<void> _turnOn(PetOverlayStatus s) async {
    if (!s.permission.usable && !await confirmRisk(context, RiskNotices.petOverlay)) return;
    if (!mounted) return;
    await ref.read(petOverlayProvider.notifier).turnOn();
  }

  @override
  Widget build(BuildContext context) {
    final l10n = context.l10n;
    final s = ref.watch(petOverlayProvider);
    if (!s.native) return const SizedBox.shrink();
    final overlay = ref.read(petOverlayProvider.notifier);
    final savedOpacity = ref.watch(petPrefsProvider.select((p) => p.overlayOpacity));
    final opacity = _previewOpacity ?? savedOpacity;
    final on = s.working;
    final refused = s.refused || (s.enabled && !s.permission.usable);
    // Sideloaded on Android 13+: the system switch may be greyed out until
    // 「允许受限制的设置」. Offered once a trip there came back empty.
    final restricted = s.refused && s.sdk >= 33 && s.permission != PetOverlayPermission.blocked;
    return SettingsSection(
      children: [
        SettingsSwitchTile(
          spot: Spots.petOutsideApp,
          subtitle: refused ? l10n.botsPetNotAuthorized : null,
          value: on,
          onChanged: (v) => unawaited(v ? _turnOn(s) : overlay.turnOff()),
        ),
        ExpandReveal(
          open: on,
          child: SettingsSegmentTile<bool>(
            spot: Spots.petDisplayWhen,
            segments: [PillSegment(false, l10n.botsPetWhenActive), PillSegment(true, l10n.botsPetAlways)],
            selected: s.alwaysShow,
            onChanged: (v) => unawaited(overlay.setAlwaysShow(v)),
          ),
        ),
        // The iOS picture-in-picture pet has no dimming of its own.
        if (!s.ios)
          ExpandReveal(
            open: on,
            child: SettingsSwitchTile(
              spot: Spots.petOverlayFade,
              subtitle: l10n.botsPetFadeIdleHint,
              value: ref.watch(petPrefsProvider.select((p) => p.fade)),
              onChanged: (v) => unawaited(ref.read(petPrefsProvider.notifier).setFade(v)),
            ),
          ),
        if (on && !s.ios)
          Row(
            children: [
              Expanded(
                child: SettingsSliderTile(
                  title: l10n.botsPetOverlayOpacity,
                  value: (opacity - 5) / 95,
                  steps: 19,
                  label: (v) => SettingsSliderTile.percent(_percent(v) / 100),
                  onChanged: (v) => setState(() => _previewOpacity = _percent(v)),
                  onChangeEnd: (v) {
                    unawaited(ref.read(petPrefsProvider.notifier).setOverlayOpacity(_percent(v)));
                    setState(() => _previewOpacity = null);
                  },
                ),
              ),
              Padding(
                padding: const EdgeInsetsDirectional.only(end: 16),
                child: Opacity(
                  key: const ValueKey('pet-opacity-preview'),
                  opacity: opacity / 100,
                  child: Icon(AppIcons.pet, size: 36, color: Theme.of(context).colorScheme.primary),
                ),
              ),
            ],
          ),
        if (on && !s.ios)
          SettingsSwitchTile(
            spot: Spots.petScreenshotHere,
            subtitle: l10n.botsPetScreenshotHereHint,
            value: ref.watch(petPrefsProvider.select((p) => p.screenshotHere)),
            onChanged: (v) => unawaited(ref.read(petPrefsProvider.notifier).setScreenshotHere(v)),
          ),
        if (on && !s.ios)
          SettingsSwitchTile(
            title: l10n.botsPetAnimateIdle,
            subtitle: l10n.botsPetAnimateIdleHint,
            value: ref.watch(petPrefsProvider.select((p) => p.animateIdle)),
            onChanged: (v) => unawaited(ref.read(petPrefsProvider.notifier).setAnimateIdle(v)),
          ),
        if (restricted)
          SettingsTile(
            title: l10n.botsPetSwitchDisabled,
            value: Text(l10n.botsPetRestrictedSettings),
            onTap: () => Navigator.of(context).push(
              MaterialPageRoute<void>(
                builder: (_) => const RestrictedSettingsGuidePage(target: RestrictedTarget.overlay),
              ),
            ),
          ),
        if (on && s.snoozed)
          SettingsTile(
            title: l10n.botsPetHiddenToday,
            value: Text(l10n.botsPetRestore),
            chevron: false,
            onTap: () => unawaited(overlay.unsnooze()),
          ),
        if (on && !s.ios) ...[
            SettingsSwitchTile(
              spot: Spots.petTapAsk,
              subtitle: l10n.botsPetTapAskHint,
              value: s.tapAsk,
              onChanged: (v) => unawaited(overlay.setTapAsk(v)),
            ),
          const PetAppShortcutsTile(),
          SettingsSwitchTile(
            spot: Spots.petAutoTuck,
            subtitle: l10n.botsPetAutoTuckHint,
            value: ref.watch(petPrefsProvider.select((p) => p.autoTuck)),
            onChanged: (v) => unawaited(ref.read(petPrefsProvider.notifier).setAutoTuck(v)),
          ),
        ],
      ],
    );
  }
}


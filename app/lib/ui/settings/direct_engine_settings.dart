import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../l10n/l10n.dart';
import '../../runtime/runtime_bridge.dart';
import '../../runtime/runtime_state.dart';
import '../common/brief_notice.dart';
import '../common/status_chip.dart';
import '../phone/trace/phone_trace_page.dart';
import '../theme/app_icons.dart';
import '../theme/theme.dart';
import 'settings_widgets.dart';

/// Launch accelerators (Direct, tawcroot, Root chroot, Droidspaces), at most one on; a
/// change applies only after a deliberate engine stop/start.
class DirectEngineSettings extends ConsumerStatefulWidget {
  const DirectEngineSettings({super.key});

  @override
  ConsumerState<DirectEngineSettings> createState() => _DirectEngineSettingsState();
}

class _DirectEngineSettingsState extends ConsumerState<DirectEngineSettings> {
  bool _saving = false;
  bool _probingDroidspaces = false;
  bool _syncingDroidspaces = false;
  bool _dsInitialized = false;

  final _dsContainerCtrl = TextEditingController();
  final _dsUserCtrl = TextEditingController();
  final _dsWorkdirCtrl = TextEditingController();
  final _dsBinCtrl = TextEditingController();

  @override
  void dispose() {
    _dsContainerCtrl.dispose();
    _dsUserCtrl.dispose();
    _dsWorkdirCtrl.dispose();
    _dsBinCtrl.dispose();
    super.dispose();
  }

  void _syncDroidspacesFields(DroidspacesConfig cfg, bool loaded) {
    if (_dsInitialized || !loaded) return;
    _dsInitialized = true;
    _dsContainerCtrl.text = cfg.containerName;
    _dsUserCtrl.text = cfg.user;
    _dsWorkdirCtrl.text = cfg.workdir;
    _dsBinCtrl.text = cfg.binaryPath;
  }

  @override
  Widget build(BuildContext context) {
    final runtime = ref.watch(localRuntimeProvider);
    final status = runtime.status;
    final l10n = context.l10n;
    final theme = Theme.of(context);
    final dsh = DshColors.of(context);
    _syncDroidspacesFields(status.droidspacesConfig, runtime.loaded);

    final stopped = !status.phase.isBusy && status.phase != RuntimePhase.running;
    final enabled =
        runtime.loaded && stopped && !_saving && (status.directEngineAvailable || status.directEngineEnabled);
    // Safe mode launches compatibly by design: not a sign the runtime needs it.
    // After Direct failed to launch, native reports the switch off until the
    // user turns it on again (a new try).
    final fallback = status.directEngineFallbackReason;
    final directFailed = fallback == 'directFailed';
    // A tawcroot, chroot or Droidspaces start's fallback is its own switch's to explain.
    final runtimeNeedsCompatible =
        !status.tawcEngineEnabled &&
        !status.chrootEngineEnabled &&
        !status.droidspacesEngineEnabled &&
        fallback != null &&
        fallback != 'safeRecovery' &&
        !directFailed &&
        !fallback.startsWith('tawcroot') &&
        !fallback.startsWith('chroot') &&
        !fallback.startsWith('droidspaces');
    final tawcFailed = fallback == 'tawcrootFailed';
    final tawcEnabled =
        runtime.loaded && stopped && !_saving && (status.tawcEngineAvailable || status.tawcEngineEnabled);
    final tawcHint = !status.tawcEngineAvailable
        ? l10n.phoneTawcUnavailable
        : tawcFailed && !status.tawcEngineEnabled
        ? l10n.phoneTawcFailedHint
        : status.tawcEngineEnabled && fallback != null && fallback != 'safeRecovery'
        ? l10n.phoneDirectCompatibleHint
        : !stopped
        ? l10n.phoneDirectStopFirst
        : status.inSafeMode
        ? l10n.phoneDirectSafeHint
        : l10n.phoneTawcHint;
    final chrootFailed = fallback == 'chrootFailed';
    final chrootEnabled =
        runtime.loaded && stopped && !_saving && (status.chrootEngineAvailable || status.chrootEngineEnabled);
    final chrootHint = !status.chrootEngineAvailable
        ? l10n.phoneChrootUnavailable
        : chrootFailed && !status.chrootEngineEnabled
        ? l10n.phoneChrootFailedHint
        : status.chrootEngineEnabled && fallback != null && fallback != 'safeRecovery'
        ? l10n.phoneDirectCompatibleHint
        : !stopped
        ? l10n.phoneDirectStopFirst
        : status.inSafeMode
        ? l10n.phoneDirectSafeHint
        : l10n.phoneChrootHint;
    final dsFailed = fallback == 'droidspacesFailed';
    final dsEnabled =
        runtime.loaded && stopped && !_saving && (status.droidspacesEngineAvailable || status.droidspacesEngineEnabled);
    final dsHint = !status.droidspacesEngineAvailable
        ? l10n.phoneDroidspacesUnavailable
        : dsFailed && !status.droidspacesEngineEnabled
        ? l10n.phoneDroidspacesFailedHint
        : status.droidspacesEngineEnabled && fallback != null && fallback != 'safeRecovery'
        ? l10n.phoneDirectCompatibleHint
        : !stopped
        ? l10n.phoneDirectStopFirst
        : status.inSafeMode
        ? l10n.phoneDirectSafeHint
        : l10n.phoneDroidspacesHint;
    final hint = !status.directEngineAvailable
        ? l10n.phoneDirectNeedsRuntime
        : directFailed && !status.directEngineEnabled
        ? l10n.phoneDirectFailedHint
        : runtimeNeedsCompatible
        ? l10n.phoneDirectCompatibleHint
        : !stopped
        ? l10n.phoneDirectStopFirst
        : status.inSafeMode
        ? l10n.phoneDirectSafeHint
        : l10n.phoneDirectHint;

    final probe = status.droidspacesProbe;
    final dsStatusTone = switch (probe) {
      final p? when p.containerRunning && p.engineUpToDate => StatusTone.ok,
      final p? when p.containerRunning => StatusTone.busy,
      final p? when p.error != null => StatusTone.warn,
      _ => StatusTone.idle,
    };
    final dsStatusText = switch (probe) {
      final p? when p.containerRunning && p.engineUpToDate => l10n.phoneDroidspacesReadyStatus,
      final p? when p.containerRunning => l10n.phoneDroidspacesNeedsSyncStatus,
      final p? when p.error != null && p.error!.isNotEmpty => p.error!,
      _ => l10n.phoneDroidspacesProbePrompt,
    };

    return SettingsSection(
      title: l10n.phoneDeveloperOptions,
      children: [
        SettingsTile(
          title: '${l10n.phoneControlTitle} · ${l10n.activityTraceTitle}',
          onTap: () => Navigator.of(context).push(MaterialPageRoute<void>(builder: (_) => const PhoneTracePage())),
        ),
        // Only after a direct launch failed: a fallback already runs compatibly
        // and the switch's hint says so.
        if (status.directEngineEnabled && status.launchSelectedMode == 'direct' && status.launchFailureReason != null)
          SettingsTile(
            title: l10n.phoneReturnCompatible,
            subtitle: stopped ? null : l10n.phoneDirectStopFirst,
            onTap: enabled ? () => _change(false) : null,
          ),
        SettingsSwitchTile(
          title: l10n.phoneDirectEngine,
          subtitle: hint,
          value: status.directEngineEnabled,
          onChanged: enabled ? _change : null,
        ),
        SettingsSwitchTile(
          title: l10n.phoneTawcEngine,
          subtitle: tawcHint,
          value: status.tawcEngineEnabled,
          onChanged: tawcEnabled ? _changeTawc : null,
        ),
        SettingsSwitchTile(
          title: l10n.phoneChrootEngine,
          subtitle: chrootHint,
          value: status.chrootEngineEnabled,
          onChanged: chrootEnabled ? _changeChroot : null,
        ),
        SettingsSwitchTile(
          title: l10n.phoneDroidspacesEngine,
          subtitle: dsHint,
          value: status.droidspacesEngineEnabled,
          onChanged: dsEnabled ? _changeDroidspaces : null,
        ),
        if (status.droidspacesEngineEnabled)
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 10, 16, 14),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Text(
                  l10n.phoneDroidspacesConfigTitle,
                  style: theme.textTheme.labelMedium?.copyWith(color: theme.colorScheme.onSurfaceVariant),
                ),
                const SizedBox(height: 8),
                Row(
                  children: [
                    StatusDot(tone: dsStatusTone, size: 7),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Text(
                        dsStatusText,
                        style: theme.textTheme.bodySmall?.copyWith(
                          color: dsStatusTone == StatusTone.ok
                              ? dsh.success
                              : theme.colorScheme.onSurfaceVariant,
                          height: 1.4,
                        ),
                      ),
                    ),
                  ],
                ),
                if (probe != null && probe.containerRunning && !probe.netHost) ...[
                  const SizedBox(height: 6),
                  Text(
                    l10n.phoneDroidspacesNatWarning,
                    style: theme.textTheme.bodySmall?.copyWith(color: dsh.warning, height: 1.4),
                  ),
                ],
                if (probe != null && probe.containers.isNotEmpty) ...[
                  const SizedBox(height: 10),
                  Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    children: [
                      for (final c in probe.containers)
                        ChoiceChip(
                          label: Text(
                            '${c.name}${c.os.isNotEmpty ? ' · ${c.os}' : ''}${c.ramLabel.isNotEmpty ? ' · ${c.ramLabel}' : ''}',
                          ),
                          selected: _dsContainerCtrl.text.trim() == c.name,
                          onSelected: (_) => setState(() => _dsContainerCtrl.text = c.name),
                        ),
                    ],
                  ),
                ],
                const SizedBox(height: 12),
                TextField(
                  controller: _dsContainerCtrl,
                  decoration: InputDecoration(
                    labelText: l10n.phoneDroidspacesContainerLabel,
                    hintText: 'ubuntu',
                  ),
                ),
                const SizedBox(height: 10),
                TextField(
                  controller: _dsUserCtrl,
                  decoration: InputDecoration(
                    labelText: l10n.phoneDroidspacesUserLabel,
                    hintText: 'root',
                  ),
                ),
                const SizedBox(height: 10),
                TextField(
                  controller: _dsWorkdirCtrl,
                  decoration: InputDecoration(
                    labelText: l10n.phoneDroidspacesWorkdirLabel,
                    hintText: '/root/workspace',
                  ),
                ),
                const SizedBox(height: 10),
                TextField(
                  controller: _dsBinCtrl,
                  decoration: InputDecoration(
                    labelText: l10n.phoneDroidspacesBinLabel,
                    hintText: '/data/local/Droidspaces/bin/droidspaces',
                  ),
                ),
                const SizedBox(height: 12),
                Row(
                  spacing: 8,
                  children: [
                    Expanded(
                      child: FilledButton.tonalIcon(
                        onPressed: _probingDroidspaces || _syncingDroidspaces ? null : _saveAndProbeDroidspaces,
                        icon: const Icon(AppIcons.refresh, size: 16),
                        label: Text(
                          _probingDroidspaces ? l10n.phoneDroidspacesProbing : l10n.phoneDroidspacesProbeAction,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                        ),
                      ),
                    ),
                    Expanded(
                      child: FilledButton.tonalIcon(
                        onPressed: _syncingDroidspaces || _probingDroidspaces || !stopped
                            ? null
                            : _syncEngineToDroidspaces,
                        icon: const Icon(AppIcons.download, size: 16),
                        label: Text(
                          _syncingDroidspaces ? l10n.phoneDroidspacesSyncing : l10n.phoneDroidspacesSyncAction,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                        ),
                      ),
                    ),
                  ],
                ),
              ],
            ),
          ),
      ],
    );
  }

  Future<void> _changeDroidspaces(bool value) async {
    setState(() => _saving = true);
    try {
      await ref.read(runtimeBridgeProvider).setDroidspacesEngine(value);
    } catch (_) {
      if (mounted) showBriefNotice(context, context.l10n.phoneDirectChangeFailed);
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  Future<void> _saveAndProbeDroidspaces() async {
    setState(() => _probingDroidspaces = true);
    try {
      final bridge = ref.read(runtimeBridgeProvider);
      await bridge.setDroidspacesConfig(
        containerName: _dsContainerCtrl.text.trim(),
        user: _dsUserCtrl.text.trim(),
        binaryPath: _dsBinCtrl.text.trim(),
        workdir: _dsWorkdirCtrl.text.trim(),
      );
      final probe = await bridge.probeDroidspaces();
      if (!mounted) return;
      final l10n = context.l10n;
      showBriefNotice(
        context,
        probe?.error?.isNotEmpty == true
            ? probe!.error!
            : probe?.containerRunning == true && probe!.engineUpToDate
            ? l10n.phoneDroidspacesReadyStatus
            : l10n.phoneDroidspacesNeedsSyncStatus,
      );
    } catch (_) {
      if (mounted) showBriefNotice(context, context.l10n.phoneDirectChangeFailed);
    } finally {
      if (mounted) setState(() => _probingDroidspaces = false);
    }
  }

  Future<void> _syncEngineToDroidspaces() async {
    setState(() => _syncingDroidspaces = true);
    try {
      final bridge = ref.read(runtimeBridgeProvider);
      await bridge.setDroidspacesConfig(
        containerName: _dsContainerCtrl.text.trim(),
        user: _dsUserCtrl.text.trim(),
        binaryPath: _dsBinCtrl.text.trim(),
        workdir: _dsWorkdirCtrl.text.trim(),
      );
      await bridge.syncDroidspacesEngine(force: true);
      if (mounted) showBriefNotice(context, context.l10n.phoneDroidspacesSyncedNotice);
    } catch (_) {
      if (mounted) showBriefNotice(context, context.l10n.phoneDroidspacesSyncFailedNotice);
    } finally {
      if (mounted) setState(() => _syncingDroidspaces = false);
    }
  }

  Future<void> _changeChroot(bool value) async {
    setState(() => _saving = true);
    try {
      await ref.read(runtimeBridgeProvider).setChrootEngine(value);
    } catch (_) {
      if (mounted) showBriefNotice(context, context.l10n.phoneDirectChangeFailed);
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  Future<void> _changeTawc(bool value) async {
    setState(() => _saving = true);
    try {
      await ref.read(runtimeBridgeProvider).setTawcEngine(value);
    } catch (_) {
      if (mounted) showBriefNotice(context, context.l10n.phoneDirectChangeFailed);
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  Future<void> _change(bool value) async {
    setState(() => _saving = true);
    try {
      await ref.read(runtimeBridgeProvider).setDirectEngine(value);
    } catch (_) {
      if (mounted) showBriefNotice(context, context.l10n.phoneDirectChangeFailed);
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }
}

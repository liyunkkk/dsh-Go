import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../l10n/l10n.dart';
import '../../runtime/runtime_bridge.dart';
import '../../runtime/runtime_state.dart';
import '../common/brief_notice.dart';
import '../common/status_chip.dart';
import '../engine/engine_status.dart' show runtimeActionError;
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
  (String, String, String, String)? _savedFields;

  bool get _busy => _saving || _probingDroidspaces || _syncingDroidspaces;
  bool _canWrite(LocalRuntimeState runtime) =>
      runtime.loaded &&
      !runtime.status.phase.isBusy &&
      runtime.status.phase != RuntimePhase.running &&
      runtime.status.currentExecutionMode == null &&
      !_busy;

  bool _canStartDroidspaces(LocalRuntimeState runtime) =>
      _canWrite(runtime) &&
      runtime.status.droidspacesEngineEnabled &&
      runtime.status.installedVersion != null &&
      !runtime.status.rootMaintenanceEnabled &&
      !_unsaved;

  bool get _unsaved => _savedFields != (
    _dsContainerCtrl.text.trim(),
    _dsUserCtrl.text.trim(),
    _dsWorkdirCtrl.text.trim(),
    _dsBinCtrl.text.trim(),
  );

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

  void _syncDroidspacesFields(DroidspacesConfig cfg, bool show) {
    if (!show) {
      _savedFields = null;
      return;
    }
    final fields = (cfg.containerName, cfg.user, cfg.workdir, cfg.binaryPath);
    if (_savedFields == fields) return; // A new probe or phase leaves the draft alone.
    _savedFields = fields;
    _displayConfig(cfg);
  }

  void _displayConfig(DroidspacesConfig cfg) {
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
    _syncDroidspacesFields(status.droidspacesConfig, runtime.loaded && status.droidspacesEngineEnabled);

    final stopped = !status.phase.isBusy && status.phase != RuntimePhase.running;
    final writable = _canWrite(runtime);
    final enabled = writable && (status.directEngineAvailable || status.directEngineEnabled);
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
    final tawcEnabled = writable && (status.tawcEngineAvailable || status.tawcEngineEnabled);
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
    final chrootEnabled = writable && (status.chrootEngineAvailable || status.chrootEngineEnabled);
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
    final dsEnabled = writable && (status.droidspacesEngineAvailable || status.droidspacesEngineEnabled);
    final dsHint = !status.droidspacesEngineAvailable
        ? l10n.phoneDroidspacesUnavailable
        : fallback == 'droidspacesFailed'
        ? l10n.phoneDroidspacesFailedHint
        : !stopped
        ? l10n.phoneDirectStopFirst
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

    final probe = _probeFor(status);
    final probeText = _probeText(l10n, probe);
    final dsStatusTone = switch (probe) {
      final p? when p.containerRunning && !p.netHost || p.error?.isNotEmpty == true => StatusTone.warn,
      final p? when p.containerRunning && p.engineUpToDate => StatusTone.ok,
      final p? when p.containerRunning => StatusTone.busy,
      _ => StatusTone.idle,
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
            onTap: enabled ? () => _setMethod((bridge) => bridge.setDirectEngine(false)) : null,
          ),
        SettingsSwitchTile(
          title: l10n.phoneDirectEngine,
          subtitle: hint,
          value: status.directEngineEnabled,
          onChanged: enabled ? (v) => _setMethod((bridge) => bridge.setDirectEngine(v)) : null,
        ),
        SettingsSwitchTile(
          title: l10n.phoneTawcEngine,
          subtitle: tawcHint,
          value: status.tawcEngineEnabled,
          onChanged: tawcEnabled ? (v) => _setMethod((bridge) => bridge.setTawcEngine(v)) : null,
        ),
        SettingsSwitchTile(
          title: l10n.phoneChrootEngine,
          subtitle: chrootHint,
          value: status.chrootEngineEnabled,
          onChanged: chrootEnabled ? (v) => _setMethod((bridge) => bridge.setChrootEngine(v)) : null,
        ),
        SettingsSwitchTile(
          title: l10n.phoneDroidspacesEngine,
          subtitle: dsHint,
          value: status.droidspacesEngineEnabled,
          onChanged: dsEnabled ? (v) => _setMethod((bridge) => bridge.setDroidspacesEngine(v)) : null,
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
                        _unsaved ? '${status.droidspacesConfig.containerName} · $probeText' : probeText,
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
                if (status.error case final error? when error.isNotEmpty) ...[
                  const SizedBox(height: 8),
                  Text(error, style: theme.textTheme.bodySmall?.copyWith(color: dsh.danger)),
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
                          onSelected: writable ? (_) => setState(() => _dsContainerCtrl.text = c.name) : null,
                        ),
                    ],
                  ),
                ],
                const SizedBox(height: 12),
                TextField(
                  enabled: writable,
                  onChanged: (_) => setState(() {}),
                  controller: _dsContainerCtrl,
                  decoration: InputDecoration(
                    labelText: l10n.phoneDroidspacesContainerLabel,
                    hintText: 'ubuntu',
                  ),
                ),
                const SizedBox(height: 10),
                TextField(
                  enabled: writable,
                  onChanged: (_) => setState(() {}),
                  controller: _dsUserCtrl,
                  decoration: InputDecoration(
                    labelText: l10n.phoneDroidspacesUserLabel,
                    hintText: 'root',
                  ),
                ),
                const SizedBox(height: 10),
                TextField(
                  enabled: writable,
                  onChanged: (_) => setState(() {}),
                  controller: _dsWorkdirCtrl,
                  decoration: InputDecoration(
                    labelText: l10n.phoneDroidspacesWorkdirLabel,
                    hintText: '/root/workspace',
                  ),
                ),
                const SizedBox(height: 10),
                TextField(
                  enabled: writable,
                  onChanged: (_) => setState(() {}),
                  controller: _dsBinCtrl,
                  decoration: InputDecoration(
                    labelText: l10n.phoneDroidspacesBinLabel,
                    hintText: '/data/local/Droidspaces/bin/droidspaces',
                  ),
                ),
                const SizedBox(height: 12),
                Wrap(
                  spacing: 8,
                  runSpacing: 8,
                  children: [
                    FilledButton.tonal(
                      onPressed: writable && _unsaved ? _saveDroidspacesConfig : null,
                      child: Text(l10n.commonSave),
                    ),
                    FilledButton.tonalIcon(
                      onPressed: runtime.loaded && !_busy ? _probeDroidspaces : null,
                      icon: const Icon(AppIcons.refresh, size: 16),
                      label: Text(_probingDroidspaces ? l10n.phoneDroidspacesProbing : l10n.phoneDroidspacesProbeAction),
                    ),
                    FilledButton.icon(
                      onPressed: _canStartDroidspaces(runtime) ? _startDroidspaces : null,
                      icon: const Icon(AppIcons.play, size: 16),
                      label: Text(l10n.phoneEngineStart),
                    ),
                    FilledButton.tonalIcon(
                      onPressed: writable && !_unsaved && _supportsSync(probe) ? _syncEngineToDroidspaces : null,
                      icon: const Icon(AppIcons.download, size: 16),
                      label: Text(_syncingDroidspaces ? l10n.phoneDroidspacesSyncing : l10n.phoneDroidspacesSyncAction),
                    ),
                  ],
                ),
              ],
            ),
          ),
      ],
    );
  }

  DroidspacesProbe? _probeFor(RuntimeStatus status) {
    final probe = status.droidspacesProbe;
    return probe?.containerName == status.droidspacesConfig.containerName ? probe : null;
  }

  String _probeText(L10n l10n, DroidspacesProbe? probe) => switch (probe) {
    final p? when p.error?.isNotEmpty == true && p.containerRunning && !p.netHost =>
      '${p.error}\n${l10n.phoneDroidspacesNatWarning}',
    final p? when p.error?.isNotEmpty == true => p.error!,
    final p? when p.containerRunning && !p.netHost => l10n.phoneDroidspacesNatWarning,
    final p? when p.containerRunning && p.engineUpToDate => l10n.phoneDroidspacesReadyStatus,
    final p? when p.containerRunning => l10n.phoneDroidspacesNeedsSyncStatus,
    _ => l10n.phoneDroidspacesProbePrompt,
  };

  bool _supportsSync(DroidspacesProbe? probe) =>
      probe != null && probe.containerRunning && probe.netHost && probe.error?.isNotEmpty != true;

  Future<void> _saveDroidspacesConfig() async {
    final runtime = ref.read(localRuntimeProvider);
    if (!_canWrite(runtime) || !runtime.status.droidspacesEngineEnabled || !_unsaved) return;
    setState(() => _saving = true);
    try {
      final saved = await ref.read(runtimeBridgeProvider).setDroidspacesConfig(
        containerName: _dsContainerCtrl.text.trim(),
        user: _dsUserCtrl.text.trim(),
        binaryPath: _dsBinCtrl.text.trim(),
        workdir: _dsWorkdirCtrl.text.trim(),
      );
      if (!mounted) return;
      _displayConfig(saved); // The host resolves empty fields to its defaults.
      showBriefNotice(context, context.l10n.commonSaved);
    } catch (error) {
      if (mounted) showBriefNotice(context, runtimeActionError(context.l10n, error, context.l10n.commonSaveFailed));
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  Future<void> _probeDroidspaces() async {
    if (_busy || !ref.read(localRuntimeProvider).status.droidspacesEngineEnabled) return;
    setState(() => _probingDroidspaces = true);
    try {
      final probe = await ref.read(runtimeBridgeProvider).probeDroidspaces();
      if (!mounted) return;
      final selected = ref.read(localRuntimeProvider).status;
      if (selected.droidspacesEngineEnabled && probe?.containerName == selected.droidspacesConfig.containerName) {
        showBriefNotice(context, '${selected.droidspacesConfig.containerName} · ${_probeText(context.l10n, probe)}');
      } else if (probe == null) {
        showBriefNotice(context, context.l10n.commonFailedTryAgain);
      }
    } catch (_) {
      if (mounted) showBriefNotice(context, context.l10n.commonFailedTryAgain);
    } finally {
      if (mounted) setState(() => _probingDroidspaces = false);
    }
  }

  Future<void> _startDroidspaces() async {
    if (!_canStartDroidspaces(ref.read(localRuntimeProvider))) return;
    setState(() => _saving = true);
    try {
      // The native start owns probe -> first-use deployment -> bridge setup -> launch.
      await ref.read(localRuntimeProvider.notifier).start();
    } catch (error) {
      if (mounted) showBriefNotice(context, runtimeActionError(context.l10n, error, context.l10n.phoneDroidspacesFailedHint));
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  Future<void> _syncEngineToDroidspaces() async {
    final runtime = ref.read(localRuntimeProvider);
    if (!_canWrite(runtime) ||
        !runtime.status.droidspacesEngineEnabled ||
        _unsaved ||
        !_supportsSync(_probeFor(runtime.status))) {
      return;
    }
    setState(() => _syncingDroidspaces = true);
    try {
      final probe = await ref.read(runtimeBridgeProvider).syncDroidspacesEngine(force: true);
      if (!mounted) return;
      final l10n = context.l10n;
      final verified = probe != null &&
          probe.containerName == runtime.status.droidspacesConfig.containerName &&
          probe.engineUpToDate && _supportsSync(probe);
      showBriefNotice(context, verified ? l10n.phoneDroidspacesSyncedNotice : l10n.phoneDroidspacesSyncFailedNotice);
    } catch (error) {
      if (mounted) showBriefNotice(context, runtimeActionError(context.l10n, error, context.l10n.phoneDroidspacesSyncFailedNotice));
    } finally {
      if (mounted) setState(() => _syncingDroidspaces = false);
    }
  }

  Future<void> _setMethod(Future<void> Function(RuntimeBridge) change) async {
    if (!_canWrite(ref.read(localRuntimeProvider))) return;
    setState(() => _saving = true);
    try {
      await change(ref.read(runtimeBridgeProvider));
    } catch (error) {
      if (mounted) showBriefNotice(context, runtimeActionError(context.l10n, error, context.l10n.phoneDirectChangeFailed));
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }
}

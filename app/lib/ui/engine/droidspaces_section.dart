import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../l10n/l10n.dart';
import '../../runtime/runtime_bridge.dart';
import '../../runtime/runtime_state.dart';
import '../common/app_dialog.dart';
import '../common/brief_notice.dart';
import '../settings/settings_widgets.dart';
import '../theme/theme.dart';
import 'engine_release_controls.dart';

/// Unified launch-method controls on the Engine screen (Android only):
/// Droidspaces native container (with config & live probe), Root chroot,
/// tawcroot, and Direct glibc launch. Mutually exclusive; changes apply on
/// the next start after stopping the engine.
class DroidspacesSection extends ConsumerStatefulWidget {
  const DroidspacesSection({super.key});

  @override
  ConsumerState<DroidspacesSection> createState() => _DroidspacesSectionState();
}

class _DroidspacesSectionState extends ConsumerState<DroidspacesSection> {
  bool _saving = false;
  bool _probing = false;
  bool _importing = false;
  bool _clearingLegacy = false;
  DroidspacesProbeResult? _probe;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      final status = ref.read(localRuntimeProvider).status;
      if (status.droidspacesOnly && !status.phase.isBusy && status.installedVersion == null) _runProbe();
    });
  }

  @override
  Widget build(BuildContext context) {
    final runtime = ref.watch(localRuntimeProvider);
    final status = runtime.status;
    final l10n = context.l10n;
    final colors = DshColors.of(context);
    final stopped = !status.phase.isBusy && status.phase != RuntimePhase.running;
    final fallback = status.directEngineFallbackReason;
    final busy = _saving || _importing || _clearingLegacy;

    final configSummary = status.droidspacesUser.isEmpty
        ? '${status.droidspacesContainerName} · root'
        : '${status.droidspacesContainerName} · ${status.droidspacesUser}';

    if (status.droidspacesOnly) {
      return SettingsSection(
        title: l10n.phoneDroidspacesSectionTitle,
        children: [
          InfoRow(label: l10n.phoneLaunchMethods, value: l10n.phoneDroidspacesOnlyBadge),
          InfoRow(label: l10n.phoneEngineActual, value: status.installedVersion ?? l10n.phoneEngineUnknown, mono: true),
          SettingsTile(
            title: l10n.phoneDroidspacesContainerConfig,
            subtitle: status.droidspacesWorkdir,
            value: Text(configSummary),
            onTap: stopped && !busy ? () => _editConfig(status) : null,
          ),
          SettingsTile(
            title: _probing ? l10n.phoneDroidspacesProbing : l10n.phoneDroidspacesProbe,
            subtitle: _probeSubtitle(l10n, droidspacesOnly: true),
            trailing: _probing
                ? const SizedBox.square(dimension: 18, child: CircularProgressIndicator(strokeWidth: 2))
                : null,
            onTap: _probing || busy || status.phase == RuntimePhase.installing ? null : _runProbe,
          ),
          if (_probe case final probe?) _buildProbeDetails(context, probe, status, stopped, colors),
          SettingsTile(
            title: _importing ? l10n.phoneDroidspacesImportRunning : l10n.phoneDroidspacesImportEngine,
            subtitle: stopped ? l10n.phoneDroidspacesImportEngineHint : l10n.phoneDirectStopFirst,
            trailing: _importing
                ? const SizedBox.square(dimension: 18, child: CircularProgressIndicator(strokeWidth: 2))
                : null,
            onTap: stopped && !busy ? _importEngine : null,
          ),
          EngineReleaseControls(
            key: ValueKey((status.droidspacesContainerName, status.droidspacesUser, status.droidspacesBinaryPath)),
            status: status,
            enabled: stopped && !busy && !_probing && !status.rootMaintenanceEnabled,
          ),
          if (status.legacyLocalRootfsMb > 0)
            SettingsTile(
              title: l10n.phoneDroidspacesClearLegacyTitle,
              subtitle: stopped
                  ? l10n.phoneDroidspacesClearLegacyHint(status.legacyLocalRootfsMb)
                  : l10n.phoneDirectStopFirst,
              trailing: _clearingLegacy
                  ? const SizedBox.square(dimension: 18, child: CircularProgressIndicator(strokeWidth: 2))
                  : null,
              onTap: stopped && !busy ? () => _clearLegacy(status.legacyLocalRootfsMb) : null,
            ),
        ],
      );
    }

    // 1. Droidspaces native container
    final dsFailed = fallback == 'droidspacesFailed';
    final dsCanToggle =
        runtime.loaded && stopped && !_saving && (status.droidspacesEngineAvailable || status.droidspacesEngineEnabled);
    final dsHint = !status.droidspacesEngineAvailable
        ? l10n.phoneDroidspacesUnavailable
        : dsFailed && !status.droidspacesEngineEnabled
        ? l10n.phoneDroidspacesFailedHint
        : fallback == 'droidspacesContainerNotRunning'
        ? l10n.phoneDroidspacesNotRunning
        : status.droidspacesEngineEnabled && fallback != null && fallback != 'safeRecovery'
        ? l10n.phoneDirectCompatibleHint
        : !stopped
        ? l10n.phoneDirectStopFirst
        : status.inSafeMode
        ? l10n.phoneDirectSafeHint
        : l10n.phoneDroidspacesHint;

    // 2. Root chroot
    final chrootFailed = fallback == 'chrootFailed';
    final chrootCanToggle =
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

    // 3. tawcroot
    final tawcFailed = fallback == 'tawcrootFailed';
    final tawcCanToggle =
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

    // 4. Direct glibc launch
    final directFailed = fallback == 'directFailed';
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
    final directCanToggle =
        runtime.loaded && stopped && !_saving && (status.directEngineAvailable || status.directEngineEnabled);
    final directHint = !status.directEngineAvailable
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

    return SettingsSection(
      title: l10n.phoneLaunchMethods,
      children: [
        SettingsSwitchTile(
          title: l10n.phoneDroidspacesEngine,
          subtitle: dsHint,
          value: status.droidspacesEngineEnabled,
          onChanged: dsCanToggle ? _changeDroidspaces : null,
        ),
        SettingsTile(
          title: l10n.phoneDroidspacesContainerConfig,
          subtitle: status.droidspacesWorkdir,
          value: Text(configSummary),
          onTap: stopped && !_saving ? () => _editConfig(status) : null,
        ),
        SettingsTile(
          title: _probing ? l10n.phoneDroidspacesProbing : l10n.phoneDroidspacesProbe,
          subtitle: _probeSubtitle(l10n, droidspacesOnly: false),
          trailing: _probing
              ? const SizedBox.square(dimension: 18, child: CircularProgressIndicator(strokeWidth: 2))
              : null,
          onTap: _probing ? null : _runProbe,
        ),
        if (_probe case final probe?) _buildProbeDetails(context, probe, status, stopped, colors),
        SettingsSwitchTile(
          title: l10n.phoneChrootEngine,
          subtitle: chrootHint,
          value: status.chrootEngineEnabled,
          onChanged: chrootCanToggle ? _changeChroot : null,
        ),
        SettingsSwitchTile(
          title: l10n.phoneTawcEngine,
          subtitle: tawcHint,
          value: status.tawcEngineEnabled,
          onChanged: tawcCanToggle ? _changeTawc : null,
        ),
        if (status.directEngineEnabled && status.launchSelectedMode == 'direct' && status.launchFailureReason != null)
          SettingsTile(
            title: l10n.phoneReturnCompatible,
            subtitle: stopped ? null : l10n.phoneDirectStopFirst,
            onTap: directCanToggle ? () => _changeDirect(false) : null,
          ),
        SettingsSwitchTile(
          title: l10n.phoneDirectEngine,
          subtitle: directHint,
          value: status.directEngineEnabled,
          onChanged: directCanToggle ? _changeDirect : null,
        ),
      ],
    );
  }

  String? _probeSubtitle(L10n l10n, {required bool droidspacesOnly}) {
    final probe = _probe;
    if (probe == null) return null;
    if (probe.error != null && probe.error!.isNotEmpty) return probe.error;
    if (probe.containerRunning) {
      if (probe.engineDeployed) return l10n.phoneDroidspacesEngineReady;
      return droidspacesOnly ? l10n.phoneDroidspacesEngineMissingSlim : l10n.phoneDroidspacesEnginePending;
    }
    return null;
  }

  Widget _buildProbeDetails(
    BuildContext context,
    DroidspacesProbeResult probe,
    RuntimeStatus status,
    bool stopped,
    DshColors colors,
  ) {
    final l10n = context.l10n;
    final small = Theme.of(context).textTheme.bodySmall;
    return Padding(
      padding: const EdgeInsets.fromLTRB(SettingsMetrics.inset, 8, SettingsMetrics.inset, 12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          if (probe.containerRunning)
            Row(
              children: [
                Icon(
                  probe.hostNetwork ? Icons.check_circle_outline : Icons.warning_amber_rounded,
                  size: 16,
                  color: probe.hostNetwork ? colors.success : colors.warning,
                ),
                const SizedBox(width: 6),
                Expanded(
                  child: Text(
                    probe.hostNetwork ? l10n.phoneDroidspacesHostNetOk : l10n.phoneDroidspacesHostNetWarn,
                    style: small?.copyWith(color: probe.hostNetwork ? colors.success : colors.warning),
                  ),
                ),
              ],
            ),
          if (probe.containers.isNotEmpty) ...[
            if (probe.containerRunning) const SizedBox(height: 8),
            Wrap(
              spacing: 8,
              runSpacing: 6,
              children: [
                for (final c in probe.containers)
                  ChoiceChip(
                    label: Text(c.os.isEmpty ? c.name : '${c.name} (${c.os})'),
                    selected: c.name == status.droidspacesContainerName,
                    onSelected: stopped && !_saving && c.name != status.droidspacesContainerName
                        ? (_) => _selectContainer(c.name)
                        : null,
                  ),
              ],
            ),
          ],
        ],
      ),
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

  Future<void> _changeDirect(bool value) async {
    setState(() => _saving = true);
    try {
      await ref.read(runtimeBridgeProvider).setDirectEngine(value);
    } catch (_) {
      if (mounted) showBriefNotice(context, context.l10n.phoneDirectChangeFailed);
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  Future<void> _selectContainer(String name) async {
    setState(() => _saving = true);
    try {
      await ref.read(runtimeBridgeProvider).setDroidspacesConfig(containerName: name);
      if (mounted) await _runProbe();
      if (mounted) showBriefNotice(context, context.l10n.phoneDroidspacesConfigSaved);
    } catch (_) {
      if (mounted) showBriefNotice(context, context.l10n.phoneDroidspacesConfigFailed);
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  Future<void> _runProbe() async {
    setState(() => _probing = true);
    try {
      final result = await ref.read(runtimeBridgeProvider).probeDroidspaces();
      if (mounted) setState(() => _probe = result);
    } catch (e) {
      if (mounted) {
        setState(() => _probe = DroidspacesProbeResult(error: '$e'));
      }
    } finally {
      if (mounted) setState(() => _probing = false);
    }
  }

  Future<void> _editConfig(RuntimeStatus status) async {
    final l10n = context.l10n;
    final nameCtrl = TextEditingController(text: status.droidspacesContainerName);
    final userCtrl = TextEditingController(text: status.droidspacesUser);
    final binCtrl = TextEditingController(text: status.droidspacesBinaryPath);
    final workCtrl = TextEditingController(text: status.droidspacesWorkdir);
    final saved = await showAppDialog<bool>(
      context: context,
      builder: (dialog) => AlertDialog(
        title: Text(l10n.phoneDroidspacesContainerConfig),
        content: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              TextField(
                controller: nameCtrl,
                decoration: InputDecoration(labelText: l10n.phoneDroidspacesFieldContainer),
              ),
              const SizedBox(height: 8),
              TextField(
                controller: userCtrl,
                decoration: InputDecoration(labelText: l10n.phoneDroidspacesFieldUser),
              ),
              const SizedBox(height: 8),
              TextField(
                controller: binCtrl,
                decoration: InputDecoration(labelText: l10n.phoneDroidspacesFieldBinary),
              ),
              const SizedBox(height: 8),
              TextField(
                controller: workCtrl,
                decoration: InputDecoration(labelText: l10n.phoneDroidspacesFieldWorkdir),
              ),
            ],
          ),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.pop(dialog, false), child: Text(l10n.commonCancel)),
          FilledButton(onPressed: () => Navigator.pop(dialog, true), child: Text(l10n.commonSave)),
        ],
      ),
    );
    final nextName = nameCtrl.text.trim();
    final nextUser = userCtrl.text.trim();
    final nextBin = binCtrl.text.trim();
    final nextWork = workCtrl.text.trim();
    nameCtrl.dispose();
    userCtrl.dispose();
    binCtrl.dispose();
    workCtrl.dispose();
    if (saved != true || !mounted) return;
    setState(() => _saving = true);
    try {
      await ref.read(runtimeBridgeProvider).setDroidspacesConfig(
        containerName: nextName,
        user: nextUser,
        binaryPath: nextBin,
        workdir: nextWork,
      );
      if (mounted) await _runProbe();
      if (mounted) showBriefNotice(context, l10n.phoneDroidspacesConfigSaved);
    } catch (_) {
      if (mounted) showBriefNotice(context, l10n.phoneDroidspacesConfigFailed);
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  Future<void> _importEngine() async {
    final l10n = context.l10n;
    final archivePath = await chooseEngineArchive(context);
    if (archivePath == null || !mounted) return;
    setState(() => _importing = true);
    try {
      await ref.read(runtimeBridgeProvider).installDroidspacesEngine(archivePath);
      if (mounted) {
        showBriefNotice(context, l10n.phoneDroidspacesImportSuccess);
        await _runProbe();
      }
    } catch (e) {
      if (mounted) showBriefNotice(context, engineFailure(l10n, e));
    } finally {
      if (mounted) setState(() => _importing = false);
    }
  }

  Future<void> _clearLegacy(int approxMb) async {
    final l10n = context.l10n;
    final ok = await showAppDialog<bool>(
      context: context,
      builder: (dialog) => AlertDialog(
        title: Text(l10n.phoneDroidspacesClearLegacyTitle),
        content: Text(l10n.phoneDroidspacesClearLegacyConfirm),
        actions: [
          TextButton(onPressed: () => Navigator.pop(dialog, false), child: Text(l10n.commonCancel)),
          FilledButton(onPressed: () => Navigator.pop(dialog, true), child: Text(l10n.commonClear)),
        ],
      ),
    );
    if (ok != true || !mounted) return;
    setState(() => _clearingLegacy = true);
    try {
      final freed = await ref.read(runtimeBridgeProvider).clearLegacyLocalRootfs();
      if (mounted) showBriefNotice(context, l10n.phoneDroidspacesClearLegacyDone(freed > 0 ? freed : approxMb));
    } catch (_) {
      if (mounted) showBriefNotice(context, l10n.phoneDirectChangeFailed);
    } finally {
      if (mounted) setState(() => _clearingLegacy = false);
    }
  }
}

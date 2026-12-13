import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../l10n/l10n.dart';
import '../../runtime/runtime_bridge.dart';
import '../../runtime/runtime_state.dart';
import '../common/app_dialog.dart';
import '../common/brief_notice.dart';
import '../settings/settings_widgets.dart';
import '../theme/theme.dart';

/// Droidspaces native Linux container controls on the Engine screen (Android only).
class DroidspacesSection extends ConsumerStatefulWidget {
  const DroidspacesSection({super.key});

  @override
  ConsumerState<DroidspacesSection> createState() => _DroidspacesSectionState();
}

class _DroidspacesSectionState extends ConsumerState<DroidspacesSection> {
  bool _saving = false;
  bool _probing = false;
  DroidspacesProbeResult? _probe;

  @override
  Widget build(BuildContext context) {
    final runtime = ref.watch(localRuntimeProvider);
    final status = runtime.status;
    final l10n = context.l10n;
    final colors = DshColors.of(context);
    final stopped = !status.phase.isBusy && status.phase != RuntimePhase.running;
    final canToggle =
        runtime.loaded && stopped && !_saving && (status.droidspacesEngineAvailable || status.droidspacesEngineEnabled);
    final fallback = status.directEngineFallbackReason;
    final dsFailed = fallback == 'droidspacesFailed';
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

    final configSummary = status.droidspacesUser.isEmpty
        ? '${status.droidspacesContainerName} · root'
        : '${status.droidspacesContainerName} · ${status.droidspacesUser}';

    return SettingsSection(
      title: l10n.phoneDroidspacesSectionTitle,
      children: [
        SettingsSwitchTile(
          title: l10n.phoneDroidspacesEngine,
          subtitle: dsHint,
          value: status.droidspacesEngineEnabled,
          onChanged: canToggle ? _toggle : null,
        ),
        SettingsTile(
          title: l10n.phoneDroidspacesContainerConfig,
          subtitle: status.droidspacesWorkdir,
          value: Text(configSummary),
          onTap: stopped && !_saving ? () => _editConfig(status) : null,
        ),
        SettingsTile(
          title: _probing ? l10n.phoneDroidspacesProbing : l10n.phoneDroidspacesProbe,
          subtitle: _probeSubtitle(l10n),
          trailing: _probing
              ? const SizedBox.square(dimension: 18, child: CircularProgressIndicator(strokeWidth: 2))
              : null,
          onTap: _probing ? null : _runProbe,
        ),
        if (_probe case final probe?) _buildProbeDetails(context, probe, status, stopped, colors),
      ],
    );
  }

  String? _probeSubtitle(L10n l10n) {
    final probe = _probe;
    if (probe == null) return null;
    if (probe.error != null && probe.error!.isNotEmpty) return probe.error;
    if (probe.containerRunning) {
      return probe.engineDeployed ? l10n.phoneDroidspacesEngineReady : l10n.phoneDroidspacesEnginePending;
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

  Future<void> _toggle(bool value) async {
    setState(() => _saving = true);
    try {
      await ref.read(runtimeBridgeProvider).setDroidspacesEngine(value);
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
      if (mounted) showBriefNotice(context, l10n.phoneDroidspacesConfigSaved);
    } catch (_) {
      if (mounted) showBriefNotice(context, l10n.phoneDroidspacesConfigFailed);
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }
}

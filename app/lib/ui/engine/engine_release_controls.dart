import 'dart:async';

import 'package:file_picker/file_picker.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../../l10n/l10n.dart';
import '../../runtime/runtime_bridge.dart';
import '../../runtime/runtime_state.dart';
import '../common/app_dialog.dart';
import '../common/brief_notice.dart';
import '../settings/settings_widgets.dart';

bool newerWorkEngine(String? current, String? target) {
  int? revision(String? id) {
    final match = RegExp(r'^r(\d+)-work-').firstMatch(id ?? '');
    return match == null ? null : int.tryParse(match[1]!);
  }

  final old = revision(current);
  final next = revision(target);
  return old != null && next != null && next > old;
}

String engineFailure(L10n l10n, Object error, {bool online = false}) {
  final reason = error is PlatformException ? error.message : null;
  return switch (reason) {
    'missing' => l10n.phoneEngineMissingPath,
    'busy' => l10n.phoneDirectStopFirst,
    'invalid' || 'digest' => l10n.phoneEngineBadArchive,
    'transfer' when online => l10n.phoneEngineNetwork,
    _ => l10n.phoneDroidspacesImportFailed,
  };
}

Future<String?> chooseEngineArchive(BuildContext context) async {
  final l10n = context.l10n;
  final field = TextEditingController();
  // Keep the path override for files only visible inside the container.
  try {
    return await showAppDialog<String>(
      context: context,
      builder: (dialog) => AlertDialog(
        title: Text(l10n.phoneDroidspacesImportEngine),
        content: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              OutlinedButton.icon(
                icon: const Icon(Icons.folder_open),
                label: Text(l10n.phoneEngineBrowse),
                onPressed: () async {
                  try {
                    final file = (await FilePicker.pickFiles()).firstOrNull;
                    if (!dialog.mounted || file == null) return;
                    final path = file.path;
                    if (path == null || !RegExp(r'\.(tar|tar\.xz|tar\.gz|txz|tgz)$', caseSensitive: false).hasMatch(path)) {
                      showBriefNotice(dialog, l10n.phoneEngineBadArchive);
                      return;
                    }
                    field.text = path;
                  } catch (_) {
                    if (dialog.mounted) showBriefNotice(dialog, l10n.phoneEngineMissingPath);
                  }
                },
              ),
              TextField(controller: field, decoration: InputDecoration(labelText: l10n.phoneDroidspacesImportFieldPath)),
            ],
          ),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.pop(dialog), child: Text(l10n.commonCancel)),
          FilledButton(
            onPressed: () {
              if (!field.text.trim().startsWith('/')) {
                showBriefNotice(dialog, l10n.phoneEngineMissingPath);
                return;
              }
              Navigator.pop(dialog, field.text.trim());
            },
            child: Text(l10n.commonInstall),
          ),
        ],
      ),
    );
  } finally {
    // The dialog can still paint for its exit animation.
    WidgetsBinding.instance.addPostFrameCallback((_) => field.dispose());
  }
}

class EngineReleaseControls extends ConsumerStatefulWidget {
  const EngineReleaseControls({super.key, required this.status, required this.enabled});
  final RuntimeStatus status;
  final bool enabled;

  @override
  ConsumerState<EngineReleaseControls> createState() => _EngineReleaseControlsState();
}

class _EngineReleaseControlsState extends ConsumerState<EngineReleaseControls> {
  bool _auto = false;
  bool _changing = false;
  bool _queued = false;
  late final _prefs = SharedPreferencesAsync();
  late final _scope = 'work.engine.${widget.status.droidspacesContainerName}.${widget.status.droidspacesUser}';

  @override
  void initState() {
    super.initState();
    if (widget.status.engineDownload) unawaited(_load());
  }

  Future<void> _load() async {
    try {
      final enabled = await _prefs.getBool('$_scope.auto');
      if (!mounted || enabled != true) return;
      setState(() => _auto = true);
      _queueUpdate();
    } catch (_) {
      // Keep downloads manual if the preference store is unavailable.
    }
  }

  @override
  void didUpdateWidget(EngineReleaseControls oldWidget) {
    super.didUpdateWidget(oldWidget);
    _queueUpdate();
  }

  bool get _available => newerWorkEngine(widget.status.installedVersion, widget.status.bundledVersion);
  bool get _eligible => widget.enabled && !_changing && _auto && _available &&
      widget.status.phase == RuntimePhase.installed && widget.status.engineDownload;

  void _queueUpdate() {
    if (!_eligible || _queued) return;
    _queued = true;
    WidgetsBinding.instance.addPostFrameCallback((_) async {
      try {
        if (!mounted || !_eligible) return;
        final version = widget.status.bundledVersion!;
        if (await _prefs.getString('$_scope.attempt') == version) return;
        if (!mounted || !_eligible || ModalRoute.isCurrentOf(context) == false) return;
        await _change(rollback: false);
      } catch (_) {
        if (mounted) showBriefNotice(context, context.l10n.phoneDroidspacesConfigFailed);
      } finally {
        _queued = false;
      }
    });
  }

  Future<void> _change({required bool rollback}) async {
    if (_changing || !widget.enabled) return;
    final l10n = context.l10n;
    final status = widget.status;
    final bridge = ref.read(runtimeBridgeProvider);
    setState(() => _changing = true);
    try {
      if (rollback) {
        await _prefs.setBool('$_scope.auto', false);
        if (!mounted) return;
        setState(() => _auto = false);
      } else if (status.bundledVersion != null) {
        // Remember the attempt even if first launch rolls back, so no loop can start.
        await _prefs.setString('$_scope.attempt', status.bundledVersion!);
      }
      if (!mounted || !widget.enabled) return;
      await bridge.changeDroidspacesEngine(status.droidspacesContainerName, rollback: rollback);
      if (mounted) showBriefNotice(context, rollback ? l10n.phoneEngineRollbackOk : l10n.phoneDroidspacesImportSuccess);
    } catch (e) {
      if (mounted) showBriefNotice(context, engineFailure(l10n, e, online: !rollback));
    } finally {
      if (mounted) setState(() => _changing = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final l10n = context.l10n;
    final status = widget.status;
    final ok = widget.enabled && !_changing;
    return Column(children: [
      if (status.engineDownload) ...[
        SettingsSwitchTile(
          title: l10n.phoneEngineAuto,
          subtitle: l10n.phoneEngineAutoHint,
          value: _auto,
          onChanged: _changing ? null : (value) async {
            try {
              await _prefs.setBool('$_scope.auto', value);
              if (!mounted) return;
              setState(() => _auto = value);
              _queueUpdate();
            } catch (_) {
              if (context.mounted) showBriefNotice(context, l10n.phoneDroidspacesConfigFailed);
            }
          },
        ),
        if (_available || status.installedVersion == null || _changing)
          SettingsTile(
            title: _changing ? l10n.phoneEngineWorking : l10n.phoneEngineDownload,
            subtitle: _changing ? null : ok ? l10n.phoneEngineDownloadHint : l10n.phoneDirectStopFirst,
            onTap: ok ? () => _change(rollback: false) : null,
          ),
      ],
      if (status.previousEngineVersion case final previous?)
        SettingsTile(
          title: l10n.phoneEngineRollback,
          subtitle: ok ? previous : l10n.phoneDirectStopFirst,
          onTap: ok ? () => _change(rollback: true) : null,
        ),
    ]);
  }
}

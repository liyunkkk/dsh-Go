import 'dart:async';

import 'package:dsh_app/l10n/l10n.dart';
import 'package:dsh_app/runtime/runtime_bridge.dart';
import 'package:dsh_app/runtime/runtime_state.dart';
import 'package:dsh_app/ui/settings/direct_engine_settings.dart';
import 'package:dsh_app/ui/settings/settings_widgets.dart';
import 'package:dsh_app/ui/theme/theme.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart' show PlatformException;
import 'package:flutter_localizations/flutter_localizations.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';

import '../support/test_fonts.dart';

class _Runtime extends LocalRuntimeController {
  _Runtime(this.initial, {this.loaded = true});
  final RuntimeStatus initial;
  final bool loaded;
  @override
  LocalRuntimeState build() => LocalRuntimeState(status: initial, loaded: loaded);
  void update(RuntimeStatus next) => state = state.copyWith(status: next);
  int starts = 0;
  @override
  Future<void> start() async {
    starts++;
  }
}

class _Bridge extends RuntimeBridge {
  final changes = <bool>[];
  Completer<void>? pending;
  bool fail = false;
  @override
  Future<void> setDirectEngine(bool enabled) async {
    changes.add(enabled);
    if (fail) throw StateError('native rejected transition');
    if (pending case final future?) await future.future;
  }

  final tawcChanges = <bool>[];
  @override
  Future<void> setTawcEngine(bool enabled) async => tawcChanges.add(enabled);

  final droidspacesChanges = <bool>[];
  @override
  Future<void> setDroidspacesEngine(bool enabled) async {
    droidspacesChanges.add(enabled);
    if (pending case final future?) await future.future;
  }

  int configWrites = 0;
  Object? saveError;
  DroidspacesConfig? lastSavedConfig;
  @override
  Future<DroidspacesConfig> setDroidspacesConfig({
    String? containerName,
    String? user,
    String? binaryPath,
    String? workdir,
  }) async {
    final cfg = DroidspacesConfig(
      containerName: containerName ?? 'ubuntu',
      user: user ?? '',
      binaryPath: binaryPath ?? '/data/local/Droidspaces/bin/droidspaces',
      workdir: workdir ?? '/root/workspace',
    );
    configWrites++;
    if (saveError case final error?) throw error;
    lastSavedConfig = cfg;
    return cfg;
  }

  DroidspacesProbe? probeResponse;
  int probeCalls = 0;
  @override
  Future<DroidspacesProbe?> probeDroidspaces() async {
    probeCalls++;
    return probeResponse;
  }

  int syncCalls = 0;
  @override
  Future<DroidspacesProbe?> syncDroidspacesEngine({bool force = true}) async {
    syncCalls++;
    return probeResponse;
  }
}

void main() {
  const stopped = RuntimeStatus(phase: RuntimePhase.installed, directEngineAvailable: true);

  Future<void> show(
    WidgetTester tester,
    _Runtime runtime,
    _Bridge bridge, {
    Locale locale = AppLocale.zhCN,
    double scale = 1,
  }) async {
    tester.view.physicalSize = const Size(320, 800);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    await tester.pumpWidget(
      ProviderScope(
        overrides: [localRuntimeProvider.overrideWith(() => runtime), runtimeBridgeProvider.overrideWithValue(bridge)],
        child: MaterialApp(
          theme: withTestFonts(buildLightTheme()),
          locale: locale,
          supportedLocales: AppLocale.supported,
          localizationsDelegates: const [L10n.delegate, ...GlobalMaterialLocalizations.delegates],
          builder: (context, child) => MediaQuery(
            data: MediaQuery.of(context).copyWith(textScaler: TextScaler.linear(scale)),
            child: child!,
          ),
          home: const Scaffold(body: SingleChildScrollView(child: DirectEngineSettings())),
        ),
      ),
    );
    // A running container awaiting sync has a continuously pulsing status dot.
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 250));
  }

  SettingsSwitchTile tile(WidgetTester tester) =>
      tester.widget<SettingsSwitchTile>(find.byType(SettingsSwitchTile).first);

  testWidgets('failed direct launch offers original compatible setter, once', (tester) async {
    final bridge = _Bridge()..pending = Completer<void>();
    await show(
      tester,
      _Runtime(
        const RuntimeStatus(
          phase: RuntimePhase.error,
          directEngineEnabled: true,
          directEngineAvailable: true,
          launchSelectedMode: 'direct',
          launchFailureReason: 'startFailed',
        ),
      ),
      bridge,
    );
    final entry = find.text(lookupL10n(AppLocale.zhCN).phoneReturnCompatible);
    expect(entry, findsOneWidget);
    await tester.tap(entry);
    await tester.pump();
    expect(bridge.changes, [false]);
    expect(tester.widget<SettingsTile>(find.ancestor(of: entry, matching: find.byType(SettingsTile))).onTap, isNull);
    bridge.pending!.complete();
    await tester.pumpAndSettle();
  });

  testWidgets('fallback while running does not silently stop or change preference', (tester) async {
    final bridge = _Bridge();
    await show(
      tester,
      _Runtime(
        const RuntimeStatus(
          phase: RuntimePhase.running,
          directEngineEnabled: true,
          directEngineAvailable: true,
          currentExecutionMode: 'proot',
          launchSelectedMode: 'proot',
          launchSpawned: true,
          directEngineFallbackReason: 'incompatibleFiles',
        ),
      ),
      bridge,
    );
    // Already compatible: the switch's hint says so, no second way back.
    final l10n = lookupL10n(AppLocale.zhCN);
    expect(find.text(l10n.phoneReturnCompatible), findsNothing);
    expect(tile(tester).subtitle, l10n.phoneDirectCompatibleHint);
    expect(tile(tester).value, isTrue);
    expect(tile(tester).onChanged, isNull);
    expect(bridge.changes, isEmpty);
  });

  testWidgets('safe mode launching compatibly is not offered as a way back', (tester) async {
    await show(
      tester,
      _Runtime(
        const RuntimeStatus(
          phase: RuntimePhase.installed,
          mode: EngineMode.safe,
          directEngineEnabled: true,
          directEngineAvailable: true,
          launchSelectedMode: 'proot',
          launchSpawned: true,
          directEngineFallbackReason: 'safeRecovery',
        ),
      ),
      _Bridge(),
    );
    final l10n = lookupL10n(AppLocale.zhCN);
    expect(find.text(l10n.phoneReturnCompatible), findsNothing);
    expect(tile(tester).subtitle, l10n.phoneDirectSafeHint);
    expect(tile(tester).onChanged, isNotNull);
  });

  test('old native status and absent fields remain default off', () {
    final old = RuntimeStatus.fromMap({'phase': 'installed'});
    expect(old.directEngineEnabled, isFalse);
    expect(old.directEngineAvailable, isFalse);
    expect(old.directEngineActive, isFalse);
    expect(old.directEngineFallbackReason, isNull);
    final direct = RuntimeStatus.fromMap({
      'phase': 'running',
      'directEngineEnabled': true,
      'directEngineAvailable': true,
      'directEngineActive': true,
    });
    expect(direct.directEngineEnabled && direct.directEngineAvailable && direct.directEngineActive, isTrue);
  });

  testWidgets('compatibility fallback shows actual method without clearing the saved choice', (tester) async {
    const status = RuntimeStatus(
      phase: RuntimePhase.running,
      directEngineAvailable: true,
      directEngineEnabled: true,
      directEngineActive: false,
      directEngineFallbackReason: 'incompatibleFiles',
    );
    await show(tester, _Runtime(status), _Bridge());
    expect(tile(tester).value, isTrue);
    expect(tile(tester).onChanged, isNull);
    expect(find.text(lookupL10n(AppLocale.zhCN).phoneDirectCompatibleHint), findsOneWidget);
    expect(tester.takeException(), isNull);
  });

  testWidgets('after Direct failed to launch the switch is off with its reason, and turning it on retries', (
    tester,
  ) async {
    const fellBack = RuntimeStatus(
      phase: RuntimePhase.installed,
      directEngineAvailable: true,
      launchSelectedMode: 'proot',
      launchSpawned: true,
      directEngineFallbackReason: 'directFailed',
    );
    final runtime = _Runtime(fellBack);
    final bridge = _Bridge();
    await show(tester, runtime, bridge);
    final l10n = lookupL10n(AppLocale.zhCN);
    expect(tile(tester).value, isFalse);
    expect(tile(tester).subtitle, l10n.phoneDirectFailedHint);
    expect(find.text(l10n.phoneReturnCompatible), findsNothing);
    await tester.tap(find.byType(Switch).first);
    await tester.pumpAndSettle();
    expect(bridge.changes, [true]);
    // Native now reports it on; the last launch's reason no longer explains the switch.
    runtime.update(
      const RuntimeStatus(
        phase: RuntimePhase.installed,
        directEngineAvailable: true,
        directEngineEnabled: true,
        launchSelectedMode: 'proot',
        launchSpawned: true,
        directEngineFallbackReason: 'directFailed',
      ),
    );
    await tester.pumpAndSettle();
    expect(tile(tester).value, isTrue);
    expect(tile(tester).subtitle, l10n.phoneDirectHint);
  });

  testWidgets('running compatibly after a failed Direct launch explains it and waits for a stop', (tester) async {
    await show(
      tester,
      _Runtime(
        const RuntimeStatus(
          phase: RuntimePhase.running,
          directEngineAvailable: true,
          currentExecutionMode: 'proot',
          launchSelectedMode: 'proot',
          launchSpawned: true,
          directEngineFallbackReason: 'directFailed',
        ),
      ),
      _Bridge(),
    );
    expect(tile(tester).subtitle, lookupL10n(AppLocale.zhCN).phoneDirectFailedHint);
    expect(tile(tester).onChanged, isNull);
  });

  testWidgets('turning it on commits once while save is pending and waits for native status', (tester) async {
    final runtime = _Runtime(stopped);
    final bridge = _Bridge()..pending = Completer<void>();
    await show(tester, runtime, bridge);
    expect(tile(tester).value, isFalse);
    expect(tile(tester).onChanged, isNotNull);
    await tester.tap(find.byType(Switch).first);
    await tester.pump();
    expect(bridge.changes, [true]);
    expect(tile(tester).onChanged, isNull);
    expect(tile(tester).value, isFalse);
    bridge.pending!.complete();
    runtime.update(
      const RuntimeStatus(phase: RuntimePhase.installed, directEngineAvailable: true, directEngineEnabled: true),
    );
    await tester.pumpAndSettle();
    expect(tile(tester).value, isTrue);
  });

  for (final phase in [RuntimePhase.installing, RuntimePhase.starting, RuntimePhase.running, RuntimePhase.stopping]) {
    testWidgets('$phase prevents launch method changes', (tester) async {
      await show(tester, _Runtime(RuntimeStatus(phase: phase, directEngineAvailable: true)), _Bridge());
      expect(tile(tester).onChanged, isNull);
    });
  }

  testWidgets('old runtime cannot enable but an already enabled preference can be turned off', (tester) async {
    final runtime = _Runtime(const RuntimeStatus(phase: RuntimePhase.installed));
    final bridge = _Bridge();
    await show(tester, runtime, bridge);
    expect(tile(tester).onChanged, isNull);
    runtime.update(const RuntimeStatus(phase: RuntimePhase.installed, directEngineEnabled: true));
    await tester.pumpAndSettle();
    expect(tile(tester).onChanged, isNotNull);
    await tester.tap(find.byType(Switch).first);
    await tester.pumpAndSettle();
    expect(bridge.changes, [false]);
  });

  testWidgets('loading is disabled and rejected changes leave the switch unchanged', (tester) async {
    await show(tester, _Runtime(stopped, loaded: false), _Bridge());
    expect(tile(tester).onChanged, isNull);
    await tester.pumpWidget(const SizedBox.shrink());
    final bridge = _Bridge()..fail = true;
    await show(tester, _Runtime(stopped), bridge);
    await tester.tap(find.byType(Switch).first);
    await tester.pumpAndSettle();
    expect(tile(tester).value, isFalse);
    expect(find.text(lookupL10n(AppLocale.zhCN).phoneDirectChangeFailed), findsOneWidget);
    expect(tester.takeException(), isNull);
  });

  Finder switchTileFinder(String title) =>
      find.ancestor(of: find.text(title), matching: find.byType(SettingsSwitchTile));

  SettingsSwitchTile tawcTile(WidgetTester tester) =>
      tester.widget<SettingsSwitchTile>(switchTileFinder(lookupL10n(AppLocale.zhCN).phoneTawcEngine));

  SettingsSwitchTile droidspacesTile(WidgetTester tester) =>
      tester.widget<SettingsSwitchTile>(switchTileFinder(lookupL10n(AppLocale.zhCN).phoneDroidspacesEngine));

  testWidgets('tawcroot switch is off by default and turns on through the bridge', (tester) async {
    final bridge = _Bridge();
    await show(tester, _Runtime(const RuntimeStatus(phase: RuntimePhase.installed, tawcEngineAvailable: true)), bridge);
    final l10n = lookupL10n(AppLocale.zhCN);
    expect(tawcTile(tester).value, isFalse);
    expect(tawcTile(tester).subtitle, l10n.phoneTawcHint);
    await tester.tap(find.descendant(of: switchTileFinder(l10n.phoneTawcEngine), matching: find.byType(Switch)));
    await tester.pumpAndSettle();
    expect(bridge.tawcChanges, [true]);
    expect(bridge.changes, isEmpty);
  });

  testWidgets('tawcroot switch explains a build without it and a failed start', (tester) async {
    final l10n = lookupL10n(AppLocale.zhCN);
    final runtime = _Runtime(const RuntimeStatus(phase: RuntimePhase.installed));
    await show(tester, runtime, _Bridge());
    expect(tawcTile(tester).subtitle, l10n.phoneTawcUnavailable);
    expect(tawcTile(tester).onChanged, isNull);
    runtime.update(
      const RuntimeStatus(
        phase: RuntimePhase.installed,
        tawcEngineAvailable: true,
        directEngineFallbackReason: 'tawcrootFailed',
      ),
    );
    await tester.pumpAndSettle();
    expect(tawcTile(tester).subtitle, l10n.phoneTawcFailedHint);
    expect(tawcTile(tester).onChanged, isNotNull);
  });

  final dsL10n = lookupL10n(AppLocale.zhCN);
  const hostProbe = DroidspacesProbe(
    containerName: 'first',
    containerRunning: true,
    netHost: true,
    containers: [DroidspacesContainerInfo(name: 'first'), DroidspacesContainerInfo(name: 'second')],
  );
  RuntimeStatus dsState(RuntimePhase phase, {
    DroidspacesConfig config = const DroidspacesConfig(containerName: 'first'),
    DroidspacesProbe? probe = hostProbe,
  }) => RuntimeStatus(
    phase: phase,
    directEngineAvailable: true,
    droidspacesEngineAvailable: true,
    droidspacesEngineEnabled: true,
    droidspacesConfig: config,
    droidspacesProbe: probe,
  );

  Finder dsSwitch() => find.descendant(of: switchTileFinder(dsL10n.phoneDroidspacesEngine), matching: find.byType(Switch));
  FilledButton action(WidgetTester tester, String label) => tester.widget<FilledButton>(
    find.ancestor(of: find.text(label), matching: find.byWidgetPredicate((w) => w is FilledButton)),
  );

  testWidgets('switching either way changes only the launch preference, never the saved target', (tester) async {
    final bridge = _Bridge();
    final runtime = _Runtime(const RuntimeStatus(phase: RuntimePhase.installed, droidspacesEngineAvailable: true));
    await show(tester, runtime, bridge);
    expect(droidspacesTile(tester).value, isFalse);
    expect(find.text(dsL10n.phoneDroidspacesConfigTitle), findsNothing);
    await tester.ensureVisible(dsSwitch());
    await tester.tap(dsSwitch());
    await tester.pump();
    expect(bridge.droidspacesChanges, [true]);

    runtime.update(dsState(RuntimePhase.installed));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 250)); // The needs-sync dot keeps animating.
    expect(find.text(dsL10n.phoneDroidspacesNeedsSyncStatus), findsOneWidget);
    final staleSync = action(tester, dsL10n.phoneDroidspacesSyncAction).onPressed!;
    bridge.pending = Completer<void>();
    await tester.ensureVisible(dsSwitch());
    await tester.tap(dsSwitch());
    staleSync(); // A second callback arriving before the next frame cannot start a sync.
    await tester.pump();
    expect(droidspacesTile(tester).onChanged, isNull);
    expect(tester.widgetList<TextField>(find.byType(TextField)).every((f) => f.enabled == false), isTrue);
    expect(action(tester, dsL10n.phoneDroidspacesProbeAction).onPressed, isNull);
    expect(action(tester, dsL10n.phoneDroidspacesSyncAction).onPressed, isNull);
    bridge.pending!.complete();
    runtime.update(const RuntimeStatus(phase: RuntimePhase.installed, droidspacesEngineAvailable: true));
    await tester.pump();
    expect(bridge.droidspacesChanges, [true, false]);
    expect(bridge.configWrites, 0);
    expect(bridge.syncCalls, 0);
    expect(find.text(dsL10n.phoneDroidspacesConfigTitle), findsNothing);
  });

  testWidgets('probing a saved target keeps a draft; only Save writes the shared path', (tester) async {
    final runtime = _Runtime(dsState(RuntimePhase.installed));
    final bridge = _Bridge()..probeResponse = hostProbe;
    await show(tester, runtime, bridge);
    const shared = '/sdcard/Download/example 项目';
    final workdir = find.byWidgetPredicate((w) => w is TextField && w.decoration?.labelText == dsL10n.phoneDroidspacesWorkdirLabel);
    final second = find.widgetWithText(ChoiceChip, 'second');
    await tester.ensureVisible(second);
    await tester.tap(second);
    await tester.ensureVisible(workdir);
    await tester.enterText(workdir, shared);
    await tester.pump();
    expect(action(tester, dsL10n.phoneDroidspacesSyncAction).onPressed, isNull);
    action(tester, dsL10n.phoneDroidspacesProbeAction).onPressed!();
    await tester.pump();
    expect(bridge.probeCalls, 1);
    expect(bridge.configWrites, 0);
    expect(bridge.syncCalls, 0);
    expect(tester.widget<TextField>(workdir).controller!.text, shared);

    action(tester, dsL10n.commonSave).onPressed!();
    await tester.pump();
    expect(bridge.configWrites, 1);
    expect(bridge.lastSavedConfig!.containerName, 'second');
    expect(bridge.lastSavedConfig!.workdir, shared);
    expect(bridge.probeCalls, 1);
    expect(bridge.syncCalls, 0);
    const newProbe = DroidspacesProbe(containerName: 'second', containerRunning: true, netHost: true);
    bridge.probeResponse = const DroidspacesProbe(
      containerName: 'second', containerRunning: true, netHost: true, engineUpToDate: true,
    );
    runtime.update(dsState(RuntimePhase.installed, config: bridge.lastSavedConfig!, probe: newProbe));
    await tester.pump();
    action(tester, dsL10n.phoneDroidspacesSyncAction).onPressed!();
    await tester.pump();
    expect(bridge.syncCalls, 1);
    expect(bridge.configWrites, 1);
  });

  for (final phase in [RuntimePhase.installing, RuntimePhase.starting, RuntimePhase.running, RuntimePhase.stopping]) {
    testWidgets('Droidspaces $phase permits a read-only probe, never a config write or sync', (tester) async {
      final runtime = _Runtime(dsState(RuntimePhase.installed));
      final bridge = _Bridge()..probeResponse = hostProbe;
      await show(tester, runtime, bridge);
      final staleSync = action(tester, dsL10n.phoneDroidspacesSyncAction).onPressed!;
      final user = find.byWidgetPredicate((w) => w is TextField && w.decoration?.labelText == dsL10n.phoneDroidspacesUserLabel);
      await tester.ensureVisible(user);
      await tester.enterText(user, 'dev');
      await tester.pump();
      final staleSave = action(tester, dsL10n.commonSave).onPressed!;
      runtime.update(dsState(phase));
      staleSave();
      staleSync();
      await tester.pump();
      expect(droidspacesTile(tester).onChanged, isNull);
      expect(tester.widgetList<TextField>(find.byType(TextField)).every((f) => f.enabled == false), isTrue);
      expect(tester.widgetList<ChoiceChip>(find.byType(ChoiceChip)).every((c) => c.onSelected == null), isTrue);
      expect(action(tester, dsL10n.commonSave).onPressed, isNull);
      expect(action(tester, dsL10n.phoneDroidspacesSyncAction).onPressed, isNull);
      action(tester, dsL10n.phoneDroidspacesProbeAction).onPressed!();
      await tester.pump();
      expect(bridge.probeCalls, 1);
      expect(bridge.configWrites, 0);
      expect(bridge.syncCalls, 0);
      expect(bridge.droidspacesChanges, isEmpty);
    });
  }

  testWidgets('a native busy refusal keeps the draft and never syncs', (tester) async {
    final bridge = _Bridge()..saveError = PlatformException(code: 'runtime_not_stopped');
    await show(tester, _Runtime(dsState(RuntimePhase.installed)), bridge);
    final second = find.widgetWithText(ChoiceChip, 'second');
    await tester.ensureVisible(second);
    await tester.tap(second);
    await tester.pump();
    action(tester, dsL10n.commonSave).onPressed!();
    await tester.pump();
    expect(find.text(dsL10n.phoneSafeStopIncomplete), findsOneWidget);
    expect(bridge.lastSavedConfig, isNull);
    expect(bridge.syncCalls, 0);
    expect(tester.widget<ChoiceChip>(second).selected, isTrue);
    expect(action(tester, dsL10n.commonSave).onPressed, isNotNull);
  });

  testWidgets('saved Droidspaces target starts through native automatic deployment without a manual sync', (tester) async {
    final runtime = _Runtime(const RuntimeStatus(
      phase: RuntimePhase.installed,
      installedVersion: 'fixture-runtime',
      droidspacesEngineAvailable: true,
      droidspacesEngineEnabled: true,
    ));
    final bridge = _Bridge();
    await show(tester, runtime, bridge);
    final start = action(tester, dsL10n.phoneEngineStart).onPressed!;
    start();
    start(); // A stale callback cannot submit a second start before the next frame.
    expect(runtime.starts, 1);
    await tester.pump();
    expect(bridge.syncCalls, 0);
    expect(bridge.configWrites, 0);
    final workdir = find.byWidgetPredicate((w) => w is TextField && w.decoration?.labelText == dsL10n.phoneDroidspacesWorkdirLabel);
    await tester.ensureVisible(workdir);
    await tester.enterText(workdir, '/shared/draft');
    await tester.pump();
    expect(action(tester, dsL10n.phoneEngineStart).onPressed, isNull);
    start();
    expect(runtime.starts, 1);
  });

  testWidgets('Droidspaces start displays the native stage error and stays disabled during launch', (tester) async {
    const detail = 'Droidspaces guest-probe: host namespace lookup failed (exit 125)';
    final runtime = _Runtime(const RuntimeStatus(
      phase: RuntimePhase.error,
      installedVersion: 'fixture-runtime',
      error: detail,
      droidspacesEngineAvailable: true,
      droidspacesEngineEnabled: true,
    ));
    await show(tester, runtime, _Bridge());
    expect(find.text(detail), findsOneWidget);
    final start = action(tester, dsL10n.phoneEngineStart).onPressed!;
    runtime.update(const RuntimeStatus(
      phase: RuntimePhase.starting,
      installedVersion: 'fixture-runtime',
      droidspacesEngineAvailable: true,
      droidspacesEngineEnabled: true,
    ));
    start();
    await tester.pump();
    expect(runtime.starts, 0);
    expect(action(tester, dsL10n.phoneEngineStart).onPressed, isNull);
    expect(find.text(detail), findsNothing);
  });

  testWidgets('non-host networking never reports a ready target or offers sync', (tester) async {
    const nat = DroidspacesProbe(containerName: 'first', containerRunning: true, netHost: false, engineUpToDate: true);
    final bridge = _Bridge()..probeResponse = nat;
    await show(tester, _Runtime(dsState(RuntimePhase.installed, probe: nat)), bridge);
    expect(find.text(dsL10n.phoneDroidspacesNatWarning), findsOneWidget);
    expect(find.text(dsL10n.phoneDroidspacesReadyStatus), findsNothing);
    expect(action(tester, dsL10n.phoneDroidspacesSyncAction).onPressed, isNull);
    expect(bridge.syncCalls, 0);
  });

  testWidgets('a failed container stays selected and can be explicitly switched off', (tester) async {
    final runtime = _Runtime(const RuntimeStatus(
      phase: RuntimePhase.error,
      droidspacesEngineAvailable: true,
      droidspacesEngineEnabled: true,
      directEngineFallbackReason: 'droidspacesFailed',
    ));
    await show(tester, runtime, _Bridge());
    expect(droidspacesTile(tester).subtitle, dsL10n.phoneDroidspacesFailedHint);
    expect(droidspacesTile(tester).value, isTrue);
    expect(droidspacesTile(tester).onChanged, isNotNull);
    expect(find.text(dsL10n.phoneDroidspacesConfigTitle), findsOneWidget);
  });

  test('droidspaces status and probe parse cleanly from native map', () {
    expect(DroidspacesProbe.fromMap({'containerRunning': true})?.netHost, isFalse);
    final status = RuntimeStatus.fromMap({
      'phase': 'running',
      'droidspacesEngineEnabled': true,
      'droidspacesEngineAvailable': true,
      'droidspacesEngineActive': true,
      'currentExecutionMode': 'droidspaces',
      'droidspacesConfig': {
        'containerName': 'ubuntu',
        'user': 'dev',
        'binaryPath': '/data/local/Droidspaces/bin/droidspaces',
        'workdir': '/root/workspace',
      },
      'droidspacesProbe': {
        'suAvailable': true,
        'binaryFound': true,
        'containerName': 'ubuntu',
        'containerRunning': true,
        'containerIp': '127.0.0.1',
        'netHost': true,
        'engineInstalled': true,
        'engineVersion': 'r15-test',
        'engineUpToDate': true,
        'containers': [
          {'name': 'ubuntu', 'os': 'Ubuntu 24.04', 'ip': '', 'pid': 1234, 'ramUsedKb': 102400},
        ],
      },
    });
    expect(status.droidspacesEngineEnabled, isTrue);
    expect(status.droidspacesEngineActive, isTrue);
    expect(status.droidspacesConfig.containerName, 'ubuntu');
    expect(status.droidspacesConfig.user, 'dev');
    expect(status.droidspacesProbe?.containerRunning, isTrue);
    expect(status.droidspacesProbe?.engineUpToDate, isTrue);
    expect(status.droidspacesProbe?.containers.single.ramLabel, '100MB');
  });

  for (final locale in AppLocale.supported) {
    testWidgets('safe mode explains proot recovery at 200% text in ${locale.languageCode}', (tester) async {
      await show(
        tester,
        _Runtime(
          const RuntimeStatus(
            phase: RuntimePhase.installed,
            mode: EngineMode.safe,
            safeState: SafeModeState.on,
            directEngineAvailable: true,
            directEngineEnabled: true,
          ),
        ),
        _Bridge(),
        locale: locale,
        scale: 2,
      );
      expect(find.text(lookupL10n(locale).phoneDirectSafeHint), findsOneWidget);
      expect(tile(tester).value, isTrue);
      expect(tester.takeException(), isNull);
    });
  }
}

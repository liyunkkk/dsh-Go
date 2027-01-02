import 'package:dsh_app/l10n/l10n.dart';
import 'package:dsh_app/runtime/runtime_bridge.dart';
import 'package:dsh_app/runtime/runtime_state.dart';
import 'package:dsh_app/ui/engine/droidspaces_section.dart';
import 'package:dsh_app/ui/engine/engine_release_controls.dart';
import 'package:dsh_app/ui/settings/settings_widgets.dart';
import 'package:dsh_app/ui/theme/theme.dart';
import 'package:flutter/material.dart';
import 'package:flutter_localizations/flutter_localizations.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';

import '../support/test_fonts.dart';

class _Runtime extends LocalRuntimeController {
  _Runtime(this.initial);
  final RuntimeStatus initial;
  @override
  LocalRuntimeState build() => LocalRuntimeState(status: initial, loaded: true);
  void update(RuntimeStatus next) => state = state.copyWith(status: next);
}

class _Bridge extends RuntimeBridge {
  final droidspacesCalls = <bool>[];
  final chrootCalls = <bool>[];
  final tawcCalls = <bool>[];
  final directCalls = <bool>[];
  final configCalls = <String?>[];
  final importCalls = <String>[];
  int clearLegacyCalls = 0;
  DroidspacesProbeResult probeResult = const DroidspacesProbeResult();

  @override
  Future<void> setDroidspacesEngine(bool enabled) async => droidspacesCalls.add(enabled);

  @override
  Future<void> setChrootEngine(bool enabled) async => chrootCalls.add(enabled);

  @override
  Future<void> setTawcEngine(bool enabled) async => tawcCalls.add(enabled);

  @override
  Future<void> setDirectEngine(bool enabled) async => directCalls.add(enabled);

  @override
  Future<void> setDroidspacesConfig({
    String? containerName,
    String? user,
    String? binaryPath,
    String? workdir,
  }) async {
    configCalls.add(containerName);
  }

  @override
  Future<DroidspacesProbeResult> probeDroidspaces() async => probeResult;

  @override
  Future<void> installDroidspacesEngine(String archivePath) async => importCalls.add(archivePath);

  @override
  Future<int> clearLegacyLocalRootfs() async {
    clearLegacyCalls++;
    return 820;
  }
}

void main() {
  test('work updates require a strictly newer pinned revision, not a custom engine', () {
    expect(newerWorkEngine('r18-work-dsh0.3', 'r19-work-dsh0.3'), isTrue);
    expect(newerWorkEngine('r19-work-dsh0.3', 'r19-work-dsh0.3'), isFalse);
    expect(newerWorkEngine('r20-work-dsh0.3', 'r19-work-dsh0.3'), isFalse);
    expect(newerWorkEngine('custom', 'r19-work-dsh0.3'), isFalse);
    expect(newerWorkEngine(null, 'r19-work-dsh0.3'), isFalse);
    const external = RuntimeStatus(phase: RuntimePhase.error, droidspacesOnly: true, bundledVersion: 'r19-work-x');
    expect(external.runtimePrepared, isTrue);
    expect(external.installedVersion, isNull);
  });

  Future<void> show(WidgetTester tester, _Runtime runtime, _Bridge bridge) async {
    tester.view.physicalSize = const Size(360, 1200);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    await tester.pumpWidget(
      ProviderScope(
        overrides: [localRuntimeProvider.overrideWith(() => runtime), runtimeBridgeProvider.overrideWithValue(bridge)],
        child: MaterialApp(
          theme: withTestFonts(buildLightTheme()),
          locale: AppLocale.zhCN,
          supportedLocales: AppLocale.supported,
          localizationsDelegates: const [L10n.delegate, ...GlobalMaterialLocalizations.delegates],
          home: const Scaffold(body: SingleChildScrollView(child: DroidspacesSection())),
        ),
      ),
    );
    await tester.pumpAndSettle();
  }

  SettingsSwitchTile switchFor(WidgetTester tester, String title) =>
      tester.widget<SettingsSwitchTile>(find.ancestor(of: find.text(title), matching: find.byType(SettingsSwitchTile)));

  testWidgets('exposes all four launch modes on Engine screen and disables while running', (tester) async {
    final l10n = lookupL10n(AppLocale.zhCN);
    final bridge = _Bridge();
    final runtime = _Runtime(
      const RuntimeStatus(
        phase: RuntimePhase.installed,
        droidspacesEngineAvailable: true,
        chrootEngineAvailable: true,
        tawcEngineAvailable: true,
        directEngineAvailable: true,
        droidspacesContainerName: 'ubuntu',
      ),
    );
    await show(tester, runtime, bridge);

    switchFor(tester, l10n.phoneDroidspacesEngine).onChanged!(true);
    await tester.pumpAndSettle();
    expect(bridge.droidspacesCalls, [true]);

    switchFor(tester, l10n.phoneChrootEngine).onChanged!(true);
    await tester.pumpAndSettle();
    expect(bridge.chrootCalls, [true]);

    switchFor(tester, l10n.phoneTawcEngine).onChanged!(true);
    await tester.pumpAndSettle();
    expect(bridge.tawcCalls, [true]);

    switchFor(tester, l10n.phoneDirectEngine).onChanged!(true);
    await tester.pumpAndSettle();
    expect(bridge.directCalls, [true]);

    runtime.update(
      const RuntimeStatus(
        phase: RuntimePhase.running,
        droidspacesEngineAvailable: true,
        droidspacesEngineEnabled: true,
        droidspacesEngineActive: true,
        chrootEngineAvailable: true,
        tawcEngineAvailable: true,
        directEngineAvailable: true,
        currentExecutionMode: 'droidspaces',
      ),
    );
    await tester.pumpAndSettle();
    expect(switchFor(tester, l10n.phoneDroidspacesEngine).onChanged, isNull);
    expect(switchFor(tester, l10n.phoneChrootEngine).onChanged, isNull);
    expect(switchFor(tester, l10n.phoneTawcEngine).onChanged, isNull);
    expect(switchFor(tester, l10n.phoneDirectEngine).onChanged, isNull);
  });

  testWidgets('probe displays host network status and selectable container chips', (tester) async {
    final bridge = _Bridge()
      ..probeResult = const DroidspacesProbeResult(
        suAvailable: true,
        binaryFound: true,
        containerName: 'ubuntu',
        containerRunning: true,
        hostNetwork: true,
        engineDeployed: true,
        containers: [
          DroidspacesContainerInfo(name: 'ubuntu', os: 'Ubuntu 24.04', ip: '127.0.0.1', pid: 100),
          DroidspacesContainerInfo(name: 'debian', os: 'Debian 12', ip: '10.0.3.2', pid: 200),
        ],
      );
    await show(
      tester,
      _Runtime(
        const RuntimeStatus(
          phase: RuntimePhase.installed,
          droidspacesEngineAvailable: true,
          droidspacesContainerName: 'ubuntu',
        ),
      ),
      bridge,
    );

    final l10n = lookupL10n(AppLocale.zhCN);
    await tester.tap(find.text(l10n.phoneDroidspacesProbe));
    await tester.pumpAndSettle();

    expect(find.text(l10n.phoneDroidspacesHostNetOk), findsOneWidget);
    expect(find.text(l10n.phoneDroidspacesEngineReady), findsOneWidget);
    await tester.tap(find.text('debian (Debian 12)'));
    await tester.pumpAndSettle();
    expect(bridge.configCalls, ['debian']);
  });

  testWidgets('droidspacesOnly mode hides local switches and exposes engine import & legacy cache cleanup', (
    tester,
  ) async {
    final l10n = lookupL10n(AppLocale.zhCN);
    final bridge = _Bridge();
    await show(
      tester,
      _Runtime(
        const RuntimeStatus(
          phase: RuntimePhase.installed,
          droidspacesOnly: true,
          legacyLocalRootfsMb: 820,
          droidspacesEngineAvailable: true,
          droidspacesEngineEnabled: true,
          droidspacesContainerName: 'ubuntu',
        ),
      ),
      bridge,
    );

    expect(find.text(l10n.phoneDroidspacesOnlyBadge), findsOneWidget);
    expect(find.text(l10n.phoneChrootEngine), findsNothing);
    expect(find.text(l10n.phoneTawcEngine), findsNothing);
    expect(find.text(l10n.phoneDirectEngine), findsNothing);

    await tester.tap(find.text(l10n.phoneDroidspacesImportEngine));
    await tester.pumpAndSettle();
    expect(find.text(l10n.phoneEngineBrowse), findsOneWidget);
    expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, isEmpty);
    await tester.enterText(find.byType(TextField), '/sdcard/Download/work dir/dsh-engine-arm64-v8a.tar.xz');
    await tester.tap(find.text(l10n.commonInstall));
    await tester.pumpAndSettle();
    expect(bridge.importCalls, ['/sdcard/Download/work dir/dsh-engine-arm64-v8a.tar.xz']);

    await tester.tap(find.text(l10n.phoneDroidspacesClearLegacyTitle));
    await tester.pumpAndSettle();
    await tester.tap(find.text(l10n.commonClear));
    await tester.pumpAndSettle();
    expect(bridge.clearLegacyCalls, 1);
  });
}

import 'package:dsh_app/l10n/l10n.dart';
import 'package:dsh_app/runtime/runtime_bridge.dart';
import 'package:dsh_app/runtime/runtime_state.dart';
import 'package:dsh_app/ui/engine/droidspaces_section.dart';
import 'package:dsh_app/ui/settings/settings_widgets.dart';
import 'package:dsh_app/ui/theme/theme.dart';
import 'package:flutter/material.dart';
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
}

class _Bridge extends RuntimeBridge {
  final toggleCalls = <bool>[];
  final configCalls = <String?>[];
  DroidspacesProbeResult probeResult = const DroidspacesProbeResult();

  @override
  Future<void> setDroidspacesEngine(bool enabled) async => toggleCalls.add(enabled);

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
}

void main() {
  Future<void> show(WidgetTester tester, _Runtime runtime, _Bridge bridge) async {
    tester.view.physicalSize = const Size(360, 800);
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

  testWidgets('toggles Droidspaces when stopped and disables toggle while running', (tester) async {
    final bridge = _Bridge();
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

    final toggle = tester.widget<SettingsSwitchTile>(find.byType(SettingsSwitchTile));
    expect(toggle.onChanged, isNotNull);
    toggle.onChanged!(true);
    await tester.pumpAndSettle();
    expect(bridge.toggleCalls, [true]);

    await show(
      tester,
      _Runtime(
        const RuntimeStatus(
          phase: RuntimePhase.running,
          droidspacesEngineAvailable: true,
          droidspacesEngineEnabled: true,
          droidspacesEngineActive: true,
          currentExecutionMode: 'droidspaces',
        ),
      ),
      bridge,
    );
    final runningToggle = tester.widget<SettingsSwitchTile>(find.byType(SettingsSwitchTile));
    expect(runningToggle.onChanged, isNull);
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
}

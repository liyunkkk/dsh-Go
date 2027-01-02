import 'package:dsh_app/desktop/platform.dart';
import 'package:dsh_app/l10n/l10n.dart';
import 'package:dsh_app/runtime/runtime_state.dart';
import 'package:dsh_app/state/drawer_view_state.dart';
import 'package:dsh_app/state/sessions_state.dart';
import 'package:dsh_app/state/settings_state.dart';
import 'package:dsh_app/ui/common/edge_fade.dart';
import 'package:dsh_app/ui/shell/home_shell.dart';
import 'package:dsh_app/ui/shell/quick_panel.dart';
import 'package:dsh_app/ui/shell/sessions_drawer.dart';
import 'package:dsh_app/ui/theme/theme.dart';
import 'package:dsh_client/dsh_client.dart' show SessionSummary;
import 'package:flutter/material.dart';
import 'package:flutter_localizations/flutter_localizations.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';

import '../chat/support/harness.dart' show testTheme;
import '../desktop/support.dart' show desktopOverrides, useDesktop;
import 'golden_harness.dart';

class _ChatPaintProbe extends CustomPainter {
  int paints = 0;

  @override
  void paint(Canvas canvas, Size size) => paints++;

  @override
  bool shouldRepaint(_ChatPaintProbe oldDelegate) => false;
}

Future<void> _pumpPanels(WidgetTester tester, _ChatPaintProbe probe, {required bool blur}) async {
  usePhoneSurface(tester);
  final sessions = [
    for (var i = 0; i < 40; i++)
      SessionSummary(
        sessionId: 'row-$i',
        updatedAt: sampleNow.subtract(Duration(seconds: i)),
        running: false,
        blank: false,
        agentAvailable: false,
      ),
  ];
  await tester.pumpWidget(
    goldenApp(
      brightness: Brightness.light,
      animations: true,
      overrides: [
        localRuntimeProvider.overrideWith(
          () => FakeRuntime(const LocalRuntimeState(loaded: true, status: runningStatus)),
        ),
        settingsProvider.overrideWith(() => FakeSettings(const AppSettings(loaded: true))),
        sessionsProvider.overrideWith(() => FakeSessions(sessions)),
        drawerScopeProvider.overrideWithValue(DrawerScope(sessions: sessions, bots: const [], scoped: false)),
        currentSessionProvider.overrideWith(() => FakeCurrentSession(null)),
      ],
      home: Theme(
        data: buildLightTheme(glassBlur: blur),
        child: AppMotionScope(
          fluid: true,
          child: HomeShell(
            initiallyOpen: true,
            chatBuilder: (_) => CustomPaint(key: const ValueKey('chat-probe'), painter: probe),
          ),
        ),
      ),
    ),
  );
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 600));
}

ClipRect _underlay(WidgetTester tester) => tester.widget(find.byKey(const ValueKey('side-panel-underlay')));

void main() {
  testWidgets('solid drawer drag retains chat paint and list position, restoring the mask on reversal', (tester) async {
    final probe = _ChatPaintProbe();
    await _pumpPanels(tester, probe, blur: false);
    final list = find.byType(DrawerSessionList);
    final scroll = find.descendant(of: list, matching: find.byType(Scrollable)).first;
    final position = tester.state<ScrollableState>(scroll).position;
    position.jumpTo(80);
    await tester.pump();
    final fade = tester.renderObject<RenderHorizontalEdgeFade>(
      find.ancestor(of: list, matching: find.byType(EdgeFadeMask)),
    );
    expect(fade.alwaysNeedsCompositing, isTrue);
    final chat = find.byKey(const ValueKey('chat-probe'));
    final openX = tester.getTopLeft(chat).dx;
    expect(openX, greaterThan(0));
    final finger = await tester.startGesture(const Offset(365, 420));
    await finger.moveBy(const Offset(-100, 0));
    await tester.pump();
    final paints = probe.paints;
    expect(paints, greaterThan(0));
    expect(fade.alwaysNeedsCompositing, isFalse);
    await finger.moveBy(const Offset(-50, 0));
    await tester.pump();
    expect(probe.paints, paints);
    expect(tester.getTopLeft(chat).dx, inExclusiveRange(0, openX));
    final visible = _underlay(tester).clipper!.getClip(const Size(390, 844));
    expect(visible.left, inExclusiveRange(0, tester.getRect(find.byType(SessionsDrawer)).right - AppShape.xl));
    expect(visible.right, 390);
    await finger.moveBy(const Offset(160, 0));
    await finger.up();
    await tester.pump();
    expect(tester.state<ScrollableState>(scroll).position, same(position));
    expect(position.pixels, 80);
    expect(fade.alwaysNeedsCompositing, isTrue);
    expect(fade.start, greaterThan(0));
    expect(fade.end, greaterThan(0));
  });

  testWidgets('scrim tap restores full chat; quick panel clips only the covered right side', (tester) async {
    await _pumpPanels(tester, _ChatPaintProbe(), blur: false);
    await tester.tapAt(const Offset(365, 420));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 400));
    expect(find.byType(SessionsDrawer), findsNothing);
    expect(_underlay(tester).clipBehavior, Clip.none);
    final finger = await tester.startGesture(const Offset(335, 420));
    await finger.moveBy(const Offset(-150, 0));
    await tester.pump();
    final visible = _underlay(tester).clipper!.getClip(const Size(390, 844));
    expect(visible.left, 0);
    expect(visible.right, inExclusiveRange(tester.getRect(find.byType(QuickPanel)).left + AppShape.xl, 390));
    await finger.up();
  });

  testWidgets('glass panel leaves the backdrop intact at rest and mid-drag', (tester) async {
    await _pumpPanels(tester, _ChatPaintProbe(), blur: true);
    expect(_underlay(tester).clipBehavior, Clip.none);
    final finger = await tester.startGesture(const Offset(365, 420));
    await finger.moveBy(const Offset(-100, 0));
    await tester.pump();
    expect(tester.getRect(find.byType(SessionsDrawer)).left, lessThan(0));
    expect(_underlay(tester).clipBehavior, Clip.none);
    await finger.up();
  });

  testWidgets('HomeShell drawer and quick-panel swipes do not rebuild chatBuilder on frame 1', (tester) async {
    usePhoneSurface(tester);
    var chatBuilds = 0;
    VoidCallback? openDrawer;

    await tester.pumpWidget(
      goldenApp(
        home: HomeShell(
          chatBuilder: (open) {
            chatBuilds++;
            openDrawer = open;
            return const SizedBox.expand(child: Center(child: Text('chat-body')));
          },
        ),
        brightness: Brightness.light,
        overrides: [
          localRuntimeProvider.overrideWith(
            () => FakeRuntime(const LocalRuntimeState(loaded: true, status: runningStatus)),
          ),
          settingsProvider.overrideWith(() => FakeSettings(const AppSettings(loaded: true))),
          sessionsProvider.overrideWith(() => FakeSessions(sampleSessions())),
        ],
      ),
    );
    await tester.pump();
    expect(openDrawer, isNotNull);
    final initialBuilds = chatBuilds;

    // Opening the sessions drawer via callback crosses 0 -> >0 without rebuilding chatBuilder.
    openDrawer!();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 120));
    await tester.pumpAndSettle();
    expect(chatBuilds, initialBuilds);

    // Dragging the drawer closed crosses >0 -> 0 without rebuilding chatBuilder.
    await tester.drag(find.byType(HomeShell), const Offset(-260, 0));
    await tester.pumpAndSettle();
    expect(chatBuilds, initialBuilds);

    // Dragging left to pull open QuickPanel crosses 0 -> >0 without rebuilding chatBuilder.
    await tester.drag(find.byType(HomeShell), const Offset(-180, 0));
    await tester.pump();
    await tester.pumpAndSettle();
    expect(chatBuilds, initialBuilds);

    // Dragging right closes QuickPanel without rebuilding chatBuilder.
    await tester.drag(find.byType(HomeShell), const Offset(220, 0));
    await tester.pumpAndSettle();
    expect(chatBuilds, initialBuilds);
    expect(tester.takeException(), isNull);
  });

  testWidgets('HomeShell toggling AppMotion.fluid preserves chat child State identity', (tester) async {
    usePhoneSurface(tester);
    var inits = 0;
    var disposes = 0;
    final disableAnimations = ValueNotifier<bool>(false);
    addTearDown(disableAnimations.dispose);

    await tester.pumpWidget(
      ValueListenableBuilder<bool>(
        valueListenable: disableAnimations,
        builder: (context, disabled, _) => MediaQuery(
          data: MediaQueryData(size: const Size(390, 844), disableAnimations: disabled),
          child: goldenApp(
            home: HomeShell(
              chatBuilder: (_) => _StatefulChatProbe(
                onInit: () => inits++,
                onDispose: () => disposes++,
              ),
            ),
            brightness: Brightness.light,
            overrides: [
              localRuntimeProvider.overrideWith(
                () => FakeRuntime(const LocalRuntimeState(loaded: true, status: runningStatus)),
              ),
              settingsProvider.overrideWith(() => FakeSettings(const AppSettings(loaded: true))),
              sessionsProvider.overrideWith(() => FakeSessions(sampleSessions())),
            ],
          ),
        ),
      ),
    );
    await tester.pump();
    expect(inits, 1);
    expect(disposes, 0);

    // Toggle fluid motion off and back on: chat child State must never unmount.
    disableAnimations.value = true;
    await tester.pump();
    disableAnimations.value = false;
    await tester.pump();
    expect(inits, 1, reason: 'toggling motion mode must not unmount and recreate ChatScreen');
    expect(disposes, 0);
  });

  testWidgets('HomeShell on desktop does not rebuild chatBuilder during window resize', (tester) async {
    useDesktop(tester, const Size(1280, 800));
    var chatBuilds = 0;

    await tester.pumpWidget(
      ProviderScope(
        overrides: desktopOverrides(),
        child: MaterialApp(
          theme: testTheme(Brightness.light),
          locale: AppLocale.zhCN,
          supportedLocales: AppLocale.supported,
          localizationsDelegates: const [L10n.delegate, ...GlobalMaterialLocalizations.delegates],
          home: HomeShell(
            chatBuilder: (_) {
              chatBuilds++;
              return const SizedBox.expand(child: Center(child: Text('desktop-chat')));
            },
          ),
        ),
      ),
    );
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 300));
    expect(isDesktop, isTrue);
    final initialBuilds = chatBuilds;
    expect(initialBuilds, greaterThan(0));

    for (final size in const [Size(1180, 760), Size(1024, 700), Size(1440, 900), Size(960, 680)]) {
      tester.view.physicalSize = size;
      await tester.pump();
    }
    expect(chatBuilds, initialBuilds, reason: 'desktop window resize must not rebuild HomeShell or chatBuilder');
    expect(tester.takeException(), isNull);
  });
}

class _StatefulChatProbe extends StatefulWidget {
  const _StatefulChatProbe({required this.onInit, required this.onDispose});
  final VoidCallback onInit;
  final VoidCallback onDispose;

  @override
  State<_StatefulChatProbe> createState() => _StatefulChatProbeState();
}

class _StatefulChatProbeState extends State<_StatefulChatProbe> {
  @override
  void initState() {
    super.initState();
    widget.onInit();
  }

  @override
  void dispose() {
    widget.onDispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => const SizedBox.expand();
}

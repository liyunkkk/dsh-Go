import 'dart:ui' show FrameTiming;

import 'package:dsh_app/performance/ime_frame_timings.dart';
import 'package:dsh_app/performance/scene_motion.dart';
import 'package:dsh_app/ui/common/keyboard_motion.dart';
import 'package:dsh_app/ui/theme/theme.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

FrameTiming _frame(int id, int ui, int raster) => FrameTiming(
  frameNumber: id,
  vsyncStart: 0,
  buildStart: 0,
  buildFinish: ui,
  rasterStart: ui,
  rasterFinish: ui + raster,
  rasterFinishWallTime: ui + raster,
);

Widget _app({bool enabled = true, ScrollController? scroll}) => MaterialApp(
  theme: buildLightTheme(glassBlur: enabled),
  builder: (context, child) => SceneMotion(glassEnabled: enabled, child: child!),
  home: Scaffold(
    body: Column(
      children: [
        const GlassSurface(blur: true, child: TextField()),
        if (scroll != null)
          Expanded(
            child: ListView(controller: scroll, children: const [SizedBox(height: 4000)]),
          ),
      ],
    ),
  ),
);

void main() {
  test('overlapping scenes deduplicate by frame and retain the budget and policy of the draw', () {
    final probe = ImeFrameTimings()
      ..markFrame(1, 120, FrameScene.input.bit | FrameScene.glassReduced.bit)
      ..markFrame(1, 120, FrameScene.scroll.bit | FrameScene.input.bit | FrameScene.glassReduced.bit)
      ..markFrame(2, 60, FrameScene.stream.bit | FrameScene.page.bit | FrameScene.glassFull.bit)
      ..markFrame(3, 90, FrameScene.drawer.bit | FrameScene.ime.bit | FrameScene.glassOff.bit);
    expect(probe.sceneSnapshot(), isEmpty);
    probe.record([_frame(1, 9000, 8400), _frame(2, 15000, 4000), _frame(3, 1000, 14000), _frame(4, 20000, 1000)]);
    probe.record([_frame(1, 30000, 30000)]);
    final scenes = probe.sceneSnapshot();
    expect(scenes, hasLength(8));
    for (final scene in scenes.values) {
      expect((scene as Map)['matchedTotal'], 1);
    }
    expect(scenes['input'], scenes['scroll']);
    expect(scenes['glassReduced'], scenes['input']);
    expect((scenes['input'] as Map)['slowFrames'], 1);
    expect((scenes['stream'] as Map)['slowFrames'], 0);
    expect(scenes['page'], scenes['glassFull']);
    expect(scenes['drawer'], probe.snapshot());
    expect(scenes['glassOff'], probe.snapshot());
  });

  test('settings first build and entrance stay separate from other page ticks and IME', () {
    final probe = ImeFrameTimings()
      ..markFrame(1, 120, FrameScene.settingsFirst.bit | FrameScene.settingsEnter.bit)
      ..markFrame(2, 120, FrameScene.settingsEnter.bit | FrameScene.page.bit)
      ..markFrame(3, 120, FrameScene.page.bit);
    probe.record([_frame(1, 9000, 3000), _frame(2, 2000, 11000), _frame(3, 1000, 4000)]);
    final scenes = probe.sceneSnapshot();
    expect((scenes['settingsFirst'] as Map)['matchedTotal'], 1);
    expect((scenes['settingsEnter'] as Map)['slowFrames'], 2);
    expect((scenes['settingsEnter'] as Map)['rasterSlow'], 1);
    expect((scenes['page'] as Map)['slowFrames'], 1);
    expect(probe.snapshot()['matchedTotal'], 0);
  });

  for (final blur in [false, true]) {
    testWidgets('moving sheets skip the shadow without replacing the editor, blur: $blur', (tester) async {
      final moving = ValueNotifier(false);
      addTearDown(moving.dispose);
      await tester.pumpWidget(
        MaterialApp(
          theme: buildLightTheme(glassBlur: blur),
          home: Scaffold(
            body: ValueListenableBuilder<bool>(
              valueListenable: moving,
              child: const GlassSurface(tier: GlassTier.sheet, child: TextField()),
              builder: (context, value, child) =>
                  LiquidGlassMotionScope(repaint: kAlwaysCompleteAnimation, moving: value, child: child!),
            ),
          ),
        ),
      );
      final surface = find.byType(GlassSurface);
      final shadow = find.descendant(of: surface, matching: find.byType(CustomPaint)).first;
      final filter = find.descendant(of: surface, matching: find.byType(BackdropFilter));
      final editor = tester.state<EditableTextState>(find.byType(EditableText));
      final render = tester.renderObject(shadow);
      final backdrop = blur ? tester.renderObject(filter) : null;
      for (final active in [false, true, false]) {
        moving.value = active;
        await tester.pump();
        expect(tester.widget<CustomPaint>(shadow).painter, active ? isNull : isNotNull);
        expect(tester.renderObject(shadow), same(render));
        expect(tester.state<EditableTextState>(find.byType(EditableText)), same(editor));
        if (blur) {
          expect(tester.renderObject(filter), same(backdrop));
          expect(tester.widget<BackdropFilter>(filter).enabled, !active);
        } else {
          expect(filter, findsNothing);
        }
      }
    });
  }

  testWidgets('edits and scrolling share one quiet period without replacing the field or moving IME', (tester) async {
    final scroll = ScrollController();
    addTearDown(scroll.dispose);
    await tester.pumpWidget(_app(scroll: scroll));
    final editor = tester.state<EditableTextState>(find.byType(EditableText));
    final glass = find.descendant(of: find.byType(GlassSurface), matching: find.byType(BackdropFilter));
    final render = tester.renderObject(glass);
    void check(bool enabled) {
      expect(tester.widget<BackdropFilter>(glass).enabled, enabled);
      expect(tester.renderObject(glass), same(render));
      expect(tester.state<EditableTextState>(find.byType(EditableText)), same(editor));
      expect(ImeMotion.activeOf(editor.context), isFalse);
    }

    check(true);
    SceneMotion.input(editor.context);
    await tester.pump(const Duration(milliseconds: 30));
    check(true);
    SceneMotion.input(editor.context);
    await tester.pump();
    check(false);
    await tester.pump(const Duration(milliseconds: 190));
    scroll.jumpTo(100);
    await tester.pump(const Duration(milliseconds: 60));
    check(false);
    await tester.pump(const Duration(milliseconds: 60));
    check(true);
    scroll.jumpTo(250);
    await tester.pump();
    check(false);
    await tester.pumpWidget(const SizedBox.shrink());
    await tester.pump(const Duration(milliseconds: 250));
    expect(tester.takeException(), isNull);
  });

  testWidgets('sampling alone does not request a frame or re-enable disabled glass', (tester) async {
    await tester.pumpWidget(_app(enabled: false));
    await tester.pumpAndSettle();
    final context = tester.element(find.byType(TextField));
    SceneMotion.input(context);
    SceneMotion.input(context);
    SceneMotion.stream(context);
    SceneMotion.drawer(context);
    SceneMotion.page(context);
    expect(tester.binding.hasScheduledFrame, isFalse);
    await tester.pump();
    expect(SceneMotion.reducedOf(tester.element(find.byType(TextField))), isFalse);
    expect(find.byType(BackdropFilter), findsNothing);
  });
}

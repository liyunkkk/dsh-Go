import 'dart:ui' show FrameTiming;

import 'package:dsh_app/performance/ime_frame_timings.dart';
import 'package:flutter_test/flutter_test.dart';

FrameTiming _frame(int number, int ui, int raster) => FrameTiming(
  frameNumber: number,
  vsyncStart: 0,
  buildStart: 0,
  buildFinish: ui,
  rasterStart: ui,
  rasterFinish: ui + raster,
  rasterFinishWallTime: ui + raster,
);

void main() {
  test('delayed batches match inset frames once, using the rate at each frame', () {
    final probe = ImeFrameTimings()
      ..mark(1, 120)
      ..mark(1, 120)
      ..mark(3, 60)
      ..mark(4, 90)
      ..mark(5, 120);
    probe.record([
      _frame(1, 8334, 2000),
      _frame(2, 90000, 90000), // unrelated
      _frame(3, 10000, 10000), // sum exceeds 16.67 ms, neither phase does
      _frame(4, 12000, 13000), // slow in both phases
      _frame(5, 8333, 9000),
    ]);
    probe.record([_frame(1, 80000, 80000)]);
    expect(probe.snapshot(), {
      'matchedTotal': 4,
      'recentFrames': 4,
      'lastHz': 120,
      'lastBudgetUs': 8333,
      'slowFrames': 3,
      'uiSlow': 2,
      'uiP95Us': 12000,
      'uiMaxUs': 12000,
      'rasterSlow': 2,
      'rasterP95Us': 13000,
      'rasterMaxUs': 13000,
    });
  });

  test('unavailable ids and rates are skipped, pending and recent histories are bounded', () {
    final probe = ImeFrameTimings()
      ..mark(-1, 120)
      ..mark(0, 0)
      ..mark(1, double.nan)
      ..record([for (var i = -1; i <= 1; i++) _frame(i, 80000, 80000)]);
    expect(probe.snapshot()['matchedTotal'], 0);
    for (var i = 1; i <= 241; i++) {
      probe.mark(i, 120);
    }
    probe.record([for (var i = 1; i <= 241; i++) _frame(i, i, i)]);
    expect(probe.snapshot()['matchedTotal'], 240);
    probe
      ..mark(242, 120)
      ..record([_frame(242, 242, 242)]);
    expect(probe.snapshot()['matchedTotal'], 241);
    expect(probe.snapshot()['recentFrames'], 240);
    expect(probe.snapshot()['uiP95Us'], 230);
  });

  testWidgets('overlapping pages keep one active sampler and release pending ids on last detach', (tester) async {
    await tester.pump();
    final probe = ImeFrameTimings()
      ..attach()
      ..attach()
      ..mark(10, 60)
      ..mark(11, 60)
      ..detach()
      ..record([_frame(10, 1, 1)])
      ..detach()
      ..record([_frame(11, 1, 1)]);
    expect(probe.snapshot()['matchedTotal'], 1);
    expect(tester.binding.hasScheduledFrame, isFalse);
  });
}

import 'dart:collection';
import 'dart:ui' show FrameTiming;

import 'package:flutter/scheduler.dart' show SchedulerBinding;

final imeFrameTimings = ImeFrameTimings();

/// A frame can draw several interactions at once. Only one glass policy is
/// recorded for that frame, irrespective of the number of surfaces or events.
enum FrameScene {
  ime, scroll, input, stream, page, drawer, glassFull, glassReduced, glassOff, settingsFirst, settingsEnter;

  int get bit => 1 << index;
}

/// Release timings arrive in batches, often after the keyboard has stopped.
/// Match marked frames at their own refresh rate. Keep no input, session,
/// geometry or wall-clock data, and keep the original IME report separate.
class ImeFrameTimings {
  static const _limit = 240;
  final _pending = <int, ({double hz, int scenes})>{};
  final _buckets = {for (final scene in FrameScene.values) scene: _FrameWindow()};
  int _clients = 0;

  void attach() {
    if (_clients++ == 0) SchedulerBinding.instance.addTimingsCallback(record);
  }

  void detach() {
    if (--_clients != 0) return;
    SchedulerBinding.instance.removeTimingsCallback(record);
    _pending.clear();
  }

  void mark(int frameNumber, double refreshRate) => markFrame(frameNumber, refreshRate, FrameScene.ime.bit);

  void markFrame(int frameNumber, double refreshRate, int scenes) {
    if (scenes == 0 || frameNumber < 0 || !refreshRate.isFinite || refreshRate <= 0) return;
    _pending[frameNumber] = (hz: refreshRate, scenes: scenes | (_pending[frameNumber]?.scenes ?? 0));
    if (_pending.length > _limit) _pending.remove(_pending.keys.first);
  }

  void record(List<FrameTiming> timings) {
    if (_pending.isEmpty) return;
    for (final timing in timings) {
      final pending = _pending.remove(timing.frameNumber);
      if (pending == null) continue;
      final sample = (
        ui: timing.buildDuration.inMicroseconds,
        raster: timing.rasterDuration.inMicroseconds,
        hz: pending.hz,
      );
      for (final scene in FrameScene.values) {
        if ((pending.scenes & scene.bit) != 0) _buckets[scene]!.add(sample);
      }
    }
  }

  Map<String, Object> snapshot() => _buckets[FrameScene.ime]!.snapshot();

  Map<String, Object> sceneSnapshot() => {
    for (final entry in _buckets.entries)
      if (entry.key != FrameScene.ime && entry.value._matched > 0) entry.key.name: entry.value.snapshot(),
  };
}

typedef _Sample = ({int ui, int raster, double hz});

class _FrameWindow {
  final _recent = Queue<_Sample>();
  int _matched = 0;

  void add(_Sample sample) {
    _matched++;
    if (_recent.length == ImeFrameTimings._limit) _recent.removeFirst();
    _recent.add(sample);
  }

  // Sort and aggregate only on export. UI and raster run in parallel; a frame
  // exceeding both budgets counts once, not twice or by summing the phases.
  Map<String, Object> snapshot() {
    final ui = <int>[];
    final raster = <int>[];
    var uiSlow = 0;
    var rasterSlow = 0;
    var slow = 0;
    for (final frame in _recent) {
      final budget = Duration.microsecondsPerSecond / frame.hz;
      ui.add(frame.ui);
      raster.add(frame.raster);
      if (frame.ui > budget) uiSlow++;
      if (frame.raster > budget) rasterSlow++;
      if (frame.ui > budget || frame.raster > budget) slow++;
    }
    ui.sort();
    raster.sort();
    final p95 = (ui.length * 0.95).ceil() - 1;
    return {
      'matchedTotal': _matched,
      'recentFrames': ui.length,
      if (ui.isNotEmpty) ...{
        'lastHz': _recent.last.hz,
        'lastBudgetUs': (Duration.microsecondsPerSecond / _recent.last.hz).round(),
        'slowFrames': slow,
        'uiSlow': uiSlow,
        'uiP95Us': ui[p95],
        'uiMaxUs': ui.last,
        'rasterSlow': rasterSlow,
        'rasterP95Us': raster[p95],
        'rasterMaxUs': raster.last,
      },
    };
  }
}

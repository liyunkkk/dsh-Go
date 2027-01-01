import 'dart:collection';
import 'dart:ui' show FrameTiming;

import 'package:flutter/scheduler.dart' show SchedulerBinding;

final imeFrameTimings = ImeFrameTimings();

/// Release timings arrive in batches, often after the keyboard has stopped.
/// Match only frames that actually changed the inset, using their own display
/// rate. Keep no input, session, geometry or wall-clock data.
class ImeFrameTimings {
  static const _limit = 240;
  final _pending = <int, double>{};
  final _recent = Queue<({int ui, int raster, double hz})>();
  int _clients = 0;
  int _matched = 0;

  void attach() {
    if (_clients++ == 0) SchedulerBinding.instance.addTimingsCallback(record);
  }

  void detach() {
    if (--_clients != 0) return;
    SchedulerBinding.instance.removeTimingsCallback(record);
    _pending.clear();
  }

  void mark(int frameNumber, double refreshRate) {
    if (frameNumber < 0 || !refreshRate.isFinite || refreshRate <= 0) return;
    _pending[frameNumber] = refreshRate;
    if (_pending.length > _limit) _pending.remove(_pending.keys.first);
  }

  void record(List<FrameTiming> timings) {
    if (_pending.isEmpty) return;
    for (final timing in timings) {
      final hz = _pending.remove(timing.frameNumber);
      if (hz == null) continue;
      _matched++;
      if (_recent.length == _limit) _recent.removeFirst();
      _recent.add((ui: timing.buildDuration.inMicroseconds, raster: timing.rasterDuration.inMicroseconds, hz: hz));
    }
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

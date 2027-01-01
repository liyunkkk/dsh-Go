// Only the settings island contributes. Never retain the handle, its target,
// or data from the page: even elapsed times come from the app's own clock.
enum IslandStage { setup, loading, inject, runtime, boot, navigation, section, slot, isolate }

int _ready = 0;
int _failed = 0;
int _warm = 0;
int _inFlight = 0;
Map<String, Object>? _lastReady;
Map<String, Object>? _lastFailure;

Map<String, Object?> islandPerformanceSnapshot() => Map.unmodifiable({
  'ready': _ready,
  'failed': _failed,
  'warm': _warm,
  'inFlightReuse': _inFlight,
  'lastReady': ?_lastReady,
  'lastFailure': ?_lastFailure,
});

class SettingsIslandTiming {
  SettingsIslandTiming(this._clock);

  final Stopwatch _clock;
  final _times = <IslandStage, int>{};
  int _start = 0;
  int _attempts = 0;
  IslandStage _stage = IslandStage.setup;

  static void reused({required bool ready}) {
    if (ready) {
      _warm++;
    } else {
      _inFlight++;
    }
  }

  void enter(IslandStage next) {
    final now = _clock.elapsedMilliseconds;
    _times[_stage] = (_times[_stage] ?? 0) + now - _start;
    _start = now;
    _stage = next;
    if (next == IslandStage.navigation) _attempts++;
  }

  String finish({required bool ready}) {
    final now = _clock.elapsedMilliseconds;
    final sample = Map<String, Object>.unmodifiable({
      'stage': _stage.name,
      'elapsedMs': now,
      'attempts': _attempts,
      for (final s in IslandStage.values)
        if (_times.containsKey(s) || s == _stage) '${s.name}Ms': (_times[s] ?? 0) + (s == _stage ? now - _start : 0),
    });
    if (ready) {
      _ready++;
      _lastReady = sample;
      return '';
    }
    _failed++;
    _lastFailure = sample;
    return sample.entries.map((e) => '${e.key}=${e.value}').join(' ');
  }
}

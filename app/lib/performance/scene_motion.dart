import 'dart:async';

import 'package:clock/clock.dart';
import 'package:flutter/scheduler.dart';
import 'package:flutter/widgets.dart';

import 'ime_frame_timings.dart';

/// One observer above the navigator. Events carry no text, route or session.
/// Events between frames belong to the next draw, not the last frame ID.
class SceneMotion extends StatefulWidget {
  const SceneMotion({super.key, required this.glassEnabled, required this.child});

  final bool glassEnabled;
  final Widget child;

  static bool reducedOf(BuildContext context) =>
      context.dependOnInheritedWidgetOfExactType<_Scope>()?.reduced ?? false;

  static _SceneMotionState? _host(BuildContext context) => context.getInheritedWidgetOfExactType<_Scope>()?.host;

  static _SceneMotionState? _visible(BuildContext context) {
    if (!context.mounted) return null;
    final host = _host(context);
    if (host == null || !TickerMode.valuesOf(context).enabled || ModalRoute.isCurrentOf(context) == false) {
      return null;
    }
    return host;
  }

  static void stream(BuildContext context) => _visible(context)?._note(FrameScene.stream);
  static void input(BuildContext context) => _visible(context)?._input();
  static void drawer(BuildContext context) => _visible(context)?._note(FrameScene.drawer, moving: true);

  // On a pop the departing route still animates, but is no longer current.
  static void page(BuildContext context) => _host(context)?._note(FrameScene.page);

  // The first build can precede the first route tick. Keep it identifiable
  // even with instant transitions; only tag ticks of the incoming hub itself.
  static void settingsFirst(BuildContext context) => _host(context)?._note(FrameScene.settingsFirst);
  static void settingsEnter(BuildContext context, {required bool moving}) =>
      _host(context)?._note(FrameScene.settingsEnter, moving: moving);

  static const imeQuiet = Duration(milliseconds: 80);

  static void ime(BuildContext context) {
    final host = _host(context);
    if (host != null) {
      host._imeUntil = host._clock.elapsedMilliseconds + imeQuiet.inMilliseconds;
      host._note(FrameScene.ime);
    } else {
      final view = View.of(context);
      imeFrameTimings.mark(view.platformDispatcher.frameData.frameNumber, view.display.refreshRate);
    }
  }

  @override
  State<SceneMotion> createState() => _SceneMotionState();
}

class _SceneMotionState extends State<SceneMotion> {
  final _clock = clock.stopwatch()..start();
  int _scenes = 0;
  bool _moving = false;
  int _imeUntil = 0;
  int? _lastInput;
  int _until = 0;
  Timer? _timer;
  bool _queued = false;
  bool _reduced = false;

  @override
  void initState() {
    super.initState();
    imeFrameTimings.attach();
  }

  @override
  void dispose() {
    _timer?.cancel();
    imeFrameTimings.detach();
    super.dispose();
  }

  void _note(FrameScene scene, {bool moving = false}) {
    if (_scenes == 0) WidgetsBinding.instance.addPostFrameCallback(_sample);
    _scenes |= scene.bit;
    _moving |= moving;
  }

  void _sample(Duration _) {
    if (!mounted) return;
    final scenes = _scenes;
    final moving = _moving;
    _scenes = 0;
    _moving = false;
    final binding = WidgetsBinding.instance;
    if (binding.lifecycleState != AppLifecycleState.resumed) return;
    // This groups *tagged interactions* by glass policy; it does not claim
    // that a shader was visible, nor attribute the entire raster time to it.
    final reduced = moving || _reduced || (scenes & FrameScene.ime.bit) != 0 || _clock.elapsedMilliseconds < _imeUntil;
    final glass = !widget.glassEnabled
        ? FrameScene.glassOff
        : reduced
        ? FrameScene.glassReduced
        : FrameScene.glassFull;
    final view = View.of(context);
    imeFrameTimings.markFrame(
      view.platformDispatcher.frameData.frameNumber,
      view.display.refreshRate,
      scenes | glass.bit,
    );
  }

  void _input() {
    _note(FrameScene.input);
    final now = _clock.elapsedMilliseconds;
    final last = _lastInput;
    _lastInput = now;
    // A single edit shouldn't switch the material twice.
    if (last != null && now - last <= 200) _hold(now + 220);
  }

  bool _scroll(ScrollUpdateNotification event) {
    final delta = event.scrollDelta?.abs() ?? 0;
    if (delta == 0) return false;
    final source = event.context;
    if (source != null && SceneMotion._visible(source) != this) return false;
    _note(FrameScene.scroll);
    // Ignore fractional corrections and the slow tail of a fling for the
    // trigger, but keep an already suspended surface cheap until it stops.
    if (delta >= 3 || _reduced) _hold(_clock.elapsedMilliseconds + 100);
    return false;
  }

  void _hold(int until) {
    if (!widget.glassEnabled) return;
    if (until > _until) _until = until;
    if (_timer != null || _queued) return;
    // A ScrollUpdate can bubble from layout. Never dirty an ancestor then.
    if (SchedulerBinding.instance.schedulerPhase == SchedulerPhase.persistentCallbacks) {
      _queued = true;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        _queued = false;
        if (mounted) _settle();
      });
    } else {
      _settle();
    }
  }

  // One timer per burst, not one cancellation/allocation each scroll tick.
  void _settle() {
    final left = _until - _clock.elapsedMilliseconds;
    _timer = left > 0 ? Timer(Duration(milliseconds: left), _settle) : null;
    if (_reduced != (_timer != null)) setState(() => _reduced = _timer != null);
  }

  @override
  Widget build(BuildContext context) => _Scope(
    host: this,
    reduced: _reduced && widget.glassEnabled,
    child: NotificationListener<ScrollUpdateNotification>(onNotification: _scroll, child: widget.child),
  );
}

class _Scope extends InheritedWidget {
  const _Scope({required this.host, required this.reduced, required super.child});

  final _SceneMotionState host;
  final bool reduced;

  @override
  bool updateShouldNotify(_Scope oldWidget) => reduced != oldWidget.reduced;
}

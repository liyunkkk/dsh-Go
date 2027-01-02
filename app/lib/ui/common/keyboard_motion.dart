// Keyboard insets that move.
//
// Android reports the keyboard's height on every frame of its animation, so
// the composer rides up with it. HarmonyOS reports only the final height, which
// would make everything above the keyboard jump. This eases between reports.

import 'dart:async';
import 'dart:math' as math;

import 'package:flutter/material.dart';

import '../../performance/ime_frame_timings.dart';
import '../../performance/scene_motion.dart';

/// The inset above Scaffold drives the chat's actual geometry. Only material
/// consumers need the moving/resting edges, not every intermediate height.
class ImeMotion extends StatefulWidget {
  const ImeMotion({super.key, required this.bottom, required this.child});

  final double bottom;
  final Widget child;

  static bool activeOf(BuildContext context) =>
      context.dependOnInheritedWidgetOfExactType<_ImeMotionScope>()?.active ?? false;

  /// Input and scroll bursts affect glass, never IME geometry or list anchoring.
  static bool deferGlassOf(BuildContext context) => activeOf(context) || SceneMotion.reducedOf(context);

  @override
  State<ImeMotion> createState() => _ImeMotionState();
}

class _ImeMotionState extends State<ImeMotion> {
  Timer? _settle;

  @override
  void initState() {
    super.initState();
    imeFrameTimings.attach();
  }

  @override
  void didUpdateWidget(ImeMotion oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.bottom == widget.bottom) return;
    if (ModalRoute.isCurrentOf(context) == false || !TickerMode.valuesOf(context).enabled) return;
    SceneMotion.ime(context);
    // Wait through short gaps in native metrics; restore once even when the
    // engine stops producing frames with the keyboard fully open.
    _settle?.cancel();
    _settle = Timer(SceneMotion.imeQuiet, () => setState(() => _settle = null));
  }

  @override
  void dispose() {
    _settle?.cancel();
    imeFrameTimings.detach();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => _ImeMotionScope(active: _settle != null, child: widget.child);
}

class _ImeMotionScope extends InheritedWidget {
  const _ImeMotionScope({required this.active, required super.child});

  final bool active;

  @override
  bool updateShouldNotify(_ImeMotionScope oldWidget) => active != oldWidget.active;
}

class EasedKeyboardInset extends StatefulWidget {
  const EasedKeyboardInset({super.key, required this.child, this.composer});

  /// Android supplies its own motion. Only soften a sudden candidate-bar
  /// collapse just after the input method committed text.
  final TextEditingController? composer;

  final Widget child;

  @override
  State<EasedKeyboardInset> createState() => _EasedKeyboardInsetState();
}

class _EasedKeyboardInsetState extends State<EasedKeyboardInset> with SingleTickerProviderStateMixin {
  static const _candidateMotion = Duration(milliseconds: 120);
  late final _motion = AnimationController(vsync: this, value: 1);
  final _commit = Stopwatch();
  bool _composing = false;

  void _watchComposition() {
    final range = widget.composer!.value.composing;
    final active = range.isValid && !range.isCollapsed;
    if (_composing && !active) {
      _commit
        ..reset()
        ..start();
    }
    _composing = active;
  }

  @override
  void initState() {
    super.initState();
    widget.composer?.addListener(_watchComposition);
  }

  @override
  void didUpdateWidget(EasedKeyboardInset oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.composer == widget.composer) return;
    oldWidget.composer?.removeListener(_watchComposition);
    _composing = false;
    _commit.stop();
    widget.composer?.addListener(_watchComposition);
  }

  double? _to;
  double _from = 0;

  /// After a change of mind, how fast it leaves [_from], in inset per run of [_motion]:
  /// the speed it already had, within three times the distance so that it can't pass a
  /// nearer target or go far the old way. Null is an uninterrupted run.
  double? _leaving;

  double get _bottom => _at(_motion.value);

  double _at(double t) {
    final change = _to! - _from;
    final leaving = _leaving;
    if (leaving == null) return _from + change * Curves.easeOutCubic.transform(t);
    if (t >= 1) return _to!;
    return math.max(0, _from + t * (leaving + t * (3 * change - 2 * leaving + t * (leaving - 2 * change))));
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final target = MediaQuery.viewInsetsOf(context).bottom;
    if (target == _to) return;
    final commit = _commit.isRunning && _commit.elapsed < _candidateMotion;
    _commit.stop();
    final followSystem = widget.composer != null && !(commit && target > 0 && target < (_to ?? 0));
    if (_to == null || followSystem || MediaQuery.disableAnimationsOf(context)) {
      _to = _from = target;
      _leaving = null;
      if (!_motion.isCompleted) _motion.value = 1;
    } else {
      final t = _motion.value;
      final step = math.min(0.01, 1 - t);
      final speed = _motion.isAnimating ? (_at(t + step) - _at(t)) / step : null;
      _from = _bottom;
      _to = target;
      final limit = 3 * (target - _from).abs();
      _leaving = speed?.clamp(-limit, limit);
      _motion.duration = widget.composer == null ? const Duration(milliseconds: 250) : _candidateMotion;
      _motion.forward(from: 0);
    }
  }

  @override
  void dispose() {
    widget.composer?.removeListener(_watchComposition);
    _motion.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final media = MediaQuery.of(context);
    return AnimatedBuilder(
      animation: _motion,
      child: widget.child,
      builder: (context, child) {
        final bottom = _bottom;
        return MediaQuery(
          data: media.copyWith(
            viewInsets: media.viewInsets.copyWith(bottom: bottom),
            padding: media.padding.copyWith(bottom: math.max(0, media.viewPadding.bottom - bottom)),
          ),
          child: child!,
        );
      },
    );
  }
}

import 'package:flutter/widgets.dart';

import '../../performance/scene_motion.dart';
import '../plugins/seats/seat_probe.dart';
import '../theme/liquid_glass.dart';

/// Keep the list (including search anchors) live from the very first frame.
/// Only the invisible plugin WebView probe waits for a successful push.
class SettingsEntrance extends StatefulWidget {
  const SettingsEntrance({super.key, required this.child});

  final Widget child;

  @override
  State<SettingsEntrance> createState() => _SettingsEntranceState();
}

class _SettingsEntranceState extends State<SettingsEntrance> {
  Animation<double>? _animation;
  bool _entered = false;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final route = ModalRoute.of(context);
    final animation = route?.animation ?? kAlwaysCompleteAnimation;
    if (identical(animation, _animation)) return;
    if (_animation == null) SceneMotion.settingsFirst(context);
    _animation?.removeListener(_tick);
    _animation = animation;
    // Hero discovery lays out a newly pushed page offstage with its proxy
    // animation temporarily at 1. That layout is not a completed entrance.
    _entered = animation.isCompleted && route?.offstage != true;
    if (!_entered) {
      animation.addListener(_tick);
      if (route?.offstage == true || animation.status == AnimationStatus.forward) {
        SceneMotion.settingsEnter(context, moving: true);
      }
    }
  }

  void _tick() {
    final animation = _animation!;
    if (animation.status == AnimationStatus.forward || animation.isCompleted) {
      SceneMotion.settingsEnter(context, moving: !animation.isCompleted);
    }
    if (animation.isCompleted) {
      animation.removeListener(_tick);
      setState(() => _entered = true);
    }
  }

  @override
  void dispose() {
    _animation?.removeListener(_tick);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => LiquidGlassMotionScope(
    repaint: _animation!,
    moving: !_entered,
    child: Stack(
      fit: StackFit.expand,
      children: [
        widget.child,
        if (_entered) const Positioned(left: 0, top: 0, child: SeatProbe()),
      ],
    ),
  );
}

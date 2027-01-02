part of 'chat_list.dart';

/// In a stable transcript, a draft changes the forward delegate, not the
/// Scrollable, the history sliver, its listeners or the floating controls.
class _ForwardRows extends InheritedWidget {
  const _ForwardRows({required this.rows, required super.child});

  final List<ChatRow> rows;

  static int lengthOf(BuildContext context) => context.dependOnInheritedWidgetOfExactType<_ForwardRows>()!.rows.length;

  @override
  bool updateShouldNotify(_ForwardRows oldWidget) =>
      identical(child, oldWidget.child) && !identical(rows, oldWidget.rows);
}

/// Keep the full list laid out behind the moving top clip while following
/// the tail. The outer box still obeys the actual dock height at every frame.
class _ChatListViewport extends StatefulWidget {
  const _ChatListViewport({
    required this.rows,
    required this.shell,
    required this.position,
    required this.onRelease,
    required this.builder,
  });

  final List<ChatRow> rows;
  final Object shell;
  final ScrollPosition? Function() position;
  final ValueChanged<double> onRelease;
  final Widget Function(BuildContext, BoxConstraints) builder;

  @override
  State<_ChatListViewport> createState() => _ChatListViewportState();
}

class _ChatListViewportState extends State<_ChatListViewport> {
  Widget? _body;
  double? _width;
  double _tall = 0;
  double _overflow = 0;
  bool _interrupted = false;

  @override
  void didUpdateWidget(_ChatListViewport oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.shell != widget.shell) _body = null;
  }

  double _height(BoxConstraints constraints, bool moving) {
    final height = constraints.maxHeight;
    if (_width != constraints.maxWidth) {
      _width = constraints.maxWidth;
      _tall = height;
    }
    _tall = math.max(_tall, height);
    if (!moving || _interrupted || height == _tall) return height;
    final p = widget.position();
    // A short chat is aligned to the top. Also leave the real bounds in
    // charge if expanding to the old height would run out of history.
    if (p == null || !p.hasContentDimensions || p.extentBefore <= _tall - p.viewportDimension) return height;
    return _tall;
  }

  @override
  Widget build(BuildContext context) {
    final moving = ImeMotion.activeOf(context);
    if (!moving) _interrupted = false;
    final list = _ForwardRows(
      rows: widget.rows,
      child: _body ??= RepaintBoundary(
        child: LayoutBuilder(builder: (context, constraints) => widget.builder(context, constraints)),
      ),
    );
    return Listener(
      onPointerDown: (_) {
        if (_overflow > 0) setState(() => _interrupted = true);
      },
      child: LayoutBuilder(
        builder: (context, constraints) {
          final height = _height(constraints, moving);
          final overflow = height - constraints.maxHeight;
          if (_overflow > 0 && overflow == 0) widget.onRelease(_overflow);
          _overflow = overflow;
          // OverflowBox shifts paint, hit testing and semantics together. On
          // release the same child gets one real viewport dimension change.
          return ClipRect(
            clipBehavior: overflow > 0 ? Clip.hardEdge : Clip.none,
            child: OverflowBox(
              alignment: Alignment.bottomCenter,
              minHeight: height,
              maxHeight: height,
              child: list,
            ),
          );
        },
      ),
    );
  }
}

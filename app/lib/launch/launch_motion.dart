// 启动画面的时长和尺寸。默认动画（小鲸鱼跳进图标）的时间线在 whale_motion.dart。
//
//   交接后     Android 默认画面播放 800 ms 后即可退场；自定义画面淡入（360 ms），播一轮
//   退场       Android 默认画面快速淡出，其他画面淡出 300 ms；轻点屏幕随时跳过
//
// 系统要求减少动画时只有静止的图标，界面可用就直接切走，不震也不响。

abstract final class LaunchMotion {
  /// The default Android intro may yield to the first page without waiting for the engine.
  static const defaultHold = Duration(milliseconds: 800);

  /// The whole layer fading away once the app is usable.
  static const leave = Duration(milliseconds: 300);

  /// A custom launch screen fading in over the system's picture.
  static const customIn = Duration(milliseconds: 360);

  /// The system's launch icon square on AOSP (launch/LaunchGeometry.kt): where a preview
  /// without a measured splash puts it.
  static const iconSize = 160.0;
}

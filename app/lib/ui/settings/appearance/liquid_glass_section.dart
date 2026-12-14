// Interactive Liquid Glass optics & Prism Aurora controls for AppearancePage.
// Adapted from AGY Go / Kyant0/AndroidLiquidGlass (Apache-2.0) and
// Obsidian Prism (GPL-3.0) / agy-claude-style (MIT).

import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../l10n/l10n.dart';
import '../../../state/appearance_state.dart';
import '../../common/liquid_controls.dart';
import '../../theme/app_icons.dart';
import '../../theme/theme.dart';
import '../settings_widgets.dart';

/// Settings › Theme section for Liquid Glass optics (refraction, 7-band
/// dispersion, transparency, intensity) and no-wallpaper home Prism Aurora
/// horizon + halftone dot-matrix wave background.
class LiquidGlassSection extends ConsumerWidget {
  const LiquidGlassSection({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final english = AppLocale.isEnglish;
    final appearance = ref.watch(appearanceProvider);
    final notifier = ref.read(appearanceProvider.notifier);
    final colors = DshColors.of(context);
    final textTheme = Theme.of(context).textTheme;

    final transparencyLabel = switch (appearance.glassTransparency) {
      >= 0.78 => english ? 'Crystal' : '极透水晶',
      <= 0.25 => english ? 'Frosted' : '浓雾遮盖',
      _ => english ? 'Balanced' : '均衡通透',
    };

    return SettingsSection(
      title: english ? 'Liquid Glass & Prism Aurora' : '液态玻璃与棱镜极光',
      footer: Text(appearance.glassStyle.description(english: english)),
      children: [
        Padding(
          padding: const EdgeInsets.fromLTRB(16, 14, 16, 10),
          child: _LiquidGlassPreviewStage(
            prismAurora: appearance.prismAurora,
            english: english,
          ),
        ),
        SettingsSegmentTile<GlassMaterialStyle>(
          icon: AppIcons.edgeGlow,
          tinted: false,
          title: english ? 'Glass material' : '玻璃质感',
          segments: [
            PillSegment(GlassMaterialStyle.liquid, GlassMaterialStyle.liquid.label(english: english)),
            PillSegment(GlassMaterialStyle.frosted, GlassMaterialStyle.frosted.label(english: english)),
            PillSegment(GlassMaterialStyle.solid, GlassMaterialStyle.solid.label(english: english)),
          ],
          selected: appearance.glassStyle,
          onChanged: (style) => unawaited(notifier.setGlassStyle(style)),
        ),
        if (appearance.glassStyle != GlassMaterialStyle.solid)
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 8, 16, 6),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Row(
                  children: [
                    Text(
                      english ? 'Glass transparency' : '玻璃通透度',
                      style: textTheme.bodyMedium,
                    ),
                    const Spacer(),
                    Text(
                      '${(appearance.glassTransparency * 100).round()}% · $transparencyLabel',
                      style: AppType.monoLabel(color: colors.textTertiary),
                    ),
                  ],
                ),
                Row(
                  children: [
                    Text(
                      english ? 'Mist' : '浓雾',
                      style: textTheme.labelSmall?.copyWith(color: colors.textTertiary),
                    ),
                    Expanded(
                      child: LiquidSlider(
                        key: const ValueKey('glass-transparency-slider'),
                        value: appearance.glassTransparency,
                        min: 0.0,
                        max: 1.0,
                        divisions: 20,
                        onChanged: (v) => unawaited(notifier.setGlassTransparency(v, persist: false)),
                        onChangeEnd: (v) => unawaited(notifier.setGlassTransparency(v, persist: true)),
                      ),
                    ),
                    Text(
                      english ? 'Clear' : '极透',
                      style: textTheme.labelSmall?.copyWith(color: colors.textTertiary),
                    ),
                  ],
                ),
              ],
            ),
          ),
        if (appearance.glassStyle == GlassMaterialStyle.liquid) ...[
          SettingsTile(
            icon: AppIcons.theme,
            tinted: false,
            title: english ? 'Edge prismatic dispersion' : '边缘棱镜色散',
            subtitle: english
                ? '7-band chromatic rainbow refraction along curved glass bevels'
                : '在曲面玻璃边沿呈现柔和 7 段光谱色散（Impeller GPU 实时渲染）',
            trailing: LiquidToggle(
              key: const ValueKey('liquid-dispersion-toggle'),
              value: appearance.liquidDispersion,
              onChanged: (v) => unawaited(notifier.setLiquidDispersion(v)),
            ),
            onTap: () => unawaited(notifier.setLiquidDispersion(!appearance.liquidDispersion)),
          ),
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 6, 16, 8),
            child: Row(
              children: [
                Text(
                  english ? 'Refraction & sheen' : '折射与高光强度',
                  style: textTheme.bodyMedium,
                ),
                const SizedBox(width: 10),
                Expanded(
                  child: LiquidSlider(
                    key: const ValueKey('liquid-intensity-slider'),
                    value: appearance.liquidIntensity,
                    min: 0.4,
                    max: 1.6,
                    divisions: 12,
                    onChanged: (v) => unawaited(notifier.setLiquidIntensity(v, persist: false)),
                    onChangeEnd: (v) => unawaited(notifier.setLiquidIntensity(v, persist: true)),
                  ),
                ),
                const SizedBox(width: 8),
                Text(
                  '${(appearance.liquidIntensity * 100).round()}%',
                  style: AppType.monoLabel(color: colors.textTertiary),
                ),
              ],
            ),
          ),
        ],
        SettingsTile(
          icon: AppIcons.providers,
          tinted: false,
          title: english ? 'Prism Aurora home backdrop' : '无壁纸主页棱镜极光背景',
          subtitle: english
              ? 'Flowing volumetric horizon aurora & halftone dot-matrix wave when no custom wallpaper is set'
              : '未设置自定义壁纸时，主页启用流动地平线体积极光与半调点阵波浪背景',
          trailing: LiquidToggle(
            key: const ValueKey('prism-aurora-toggle'),
            value: appearance.prismAurora,
            onChanged: (v) => unawaited(notifier.setPrismAurora(v)),
          ),
          onTap: () => unawaited(notifier.setPrismAurora(!appearance.prismAurora)),
        ),
      ],
    );
  }
}

/// Interactive Liquid Glass showcase stage: drag the floating glass capsule
/// across the Prism Aurora & geometric grid to inspect live lens refraction.
class _LiquidGlassPreviewStage extends StatefulWidget {
  const _LiquidGlassPreviewStage({required this.prismAurora, required this.english});

  final bool prismAurora;
  final bool english;

  @override
  State<_LiquidGlassPreviewStage> createState() => _LiquidGlassPreviewStageState();
}

class _LiquidGlassPreviewStageState extends State<_LiquidGlassPreviewStage> {
  final ValueNotifier<Offset> _offset = ValueNotifier<Offset>(Offset.zero);

  @override
  void dispose() {
    _offset.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final scheme = theme.colorScheme;
    final surfaces = DshSurfaces.of(context);
    final dark = theme.brightness == Brightness.dark;
    final accent = surfaces.accent;

    return RepaintBoundary(
      child: ClipRSuperellipse(
        borderRadius: AppShape.radiusXl,
        child: SizedBox(
          key: const ValueKey('liquid-glass-preview'),
          height: 160,
          child: LayoutBuilder(
            builder: (context, constraints) {
              final maxDx = (constraints.maxWidth * 0.24).clamp(24.0, 96.0);
              const maxDy = 32.0;
              return Stack(
                fit: StackFit.expand,
                children: [
                  RepaintBoundary(
                    child: Stack(
                      fit: StackFit.expand,
                      children: [
                        DecoratedBox(
                          decoration: BoxDecoration(
                            gradient: LinearGradient(
                              begin: Alignment.topLeft,
                              end: Alignment.bottomRight,
                              colors: dark
                                  ? [
                                      accent.containerDark,
                                      surfaces.backdropTop,
                                      accent.hazeDark,
                                    ]
                                  : [
                                      accent.glow,
                                      surfaces.backdropTop,
                                      accent.haze,
                                    ],
                            ),
                          ),
                        ),
                        if (widget.prismAurora)
                          PrismAuroraLayer(
                            brightness: theme.brightness,
                            mode: PrismAuroraMode.welcome,
                            reachOverride: 0.72,
                            animate: false,
                          ),
                        CustomPaint(
                          painter: _PreviewPatternPainter(
                            primary: accent.seedFor(theme.brightness),
                            secondary: dark ? accent.hazeDark : accent.haze,
                            ink: scheme.onSurface,
                            dark: dark,
                          ),
                        ),
                      ],
                    ),
                  ),
                  ValueListenableBuilder<Offset>(
                    valueListenable: _offset,
                    builder: (context, delta, _) {
                      return Center(
                        child: Transform.translate(
                          offset: delta,
                          child: GestureDetector(
                            onPanUpdate: (d) {
                              final next = _offset.value + d.delta;
                              _offset.value = Offset(
                                next.dx.clamp(-maxDx, maxDx),
                                next.dy.clamp(-maxDy, maxDy),
                              );
                            },
                            onDoubleTap: () => _offset.value = Offset.zero,
                            child: Row(
                              mainAxisSize: MainAxisSize.min,
                              children: [
                                GlassSurface(
                                  tier: GlassTier.chrome,
                                  stadium: true,
                                  repaint: _offset,
                                  child: Padding(
                                    padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 10),
                                    child: Row(
                                      mainAxisSize: MainAxisSize.min,
                                      children: [
                                        Icon(AppIcons.edgeGlow, size: 18, color: scheme.primary),
                                        const SizedBox(width: 8),
                                        Column(
                                          mainAxisSize: MainAxisSize.min,
                                          crossAxisAlignment: CrossAxisAlignment.start,
                                          children: [
                                            Text(
                                              '${surfaces.glassStyle.label(english: widget.english)} · ${(surfaces.glassTransparency * 100).round()}%',
                                              style: theme.textTheme.titleSmall?.copyWith(fontWeight: FontWeight.w600),
                                            ),
                                            Text(
                                              widget.english ? 'Drag capsule to inspect lens refraction' : '拖动胶囊体验实时透镜折射',
                                              style: theme.textTheme.labelSmall?.copyWith(
                                                color: DshColors.of(context).textTertiary,
                                              ),
                                            ),
                                          ],
                                        ),
                                      ],
                                    ),
                                  ),
                                ),
                                const SizedBox(width: 10),
                                SizedBox.square(
                                  dimension: 46,
                                  child: GlassSurface(
                                    tier: GlassTier.chrome,
                                    circle: true,
                                    repaint: _offset,
                                    onTap: () => _offset.value = Offset.zero,
                                    child: Center(
                                      child: Icon(AppIcons.providers, size: 20, color: scheme.primary),
                                    ),
                                  ),
                                ),
                              ],
                            ),
                          ),
                        ),
                      );
                    },
                  ),
                ],
              );
            },
          ),
        ),
      ),
    );
  }
}

class _PreviewPatternPainter extends CustomPainter {
  const _PreviewPatternPainter({
    required this.primary,
    required this.secondary,
    required this.ink,
    required this.dark,
  });

  final Color primary;
  final Color secondary;
  final Color ink;
  final bool dark;

  @override
  void paint(Canvas canvas, Size size) {
    void orb(Offset center, double radius, Color color) {
      final bounds = Rect.fromCircle(center: center, radius: radius);
      canvas.drawCircle(
        center,
        radius,
        Paint()..shader = RadialGradient(colors: [color, color.withValues(alpha: 0)]).createShader(bounds),
      );
    }

    orb(Offset(size.width * 0.20, size.height * 0.28), size.height * 0.52, primary.withValues(alpha: dark ? 0.50 : 0.45));
    orb(
      Offset(size.width * 0.80, size.height * 0.72),
      size.height * 0.56,
      Color.lerp(secondary, const Color(0xFF8B6BFF), 0.55)!.withValues(alpha: dark ? 0.44 : 0.40),
    );
    orb(
      Offset(size.width * 0.58, size.height * 0.22),
      size.height * 0.36,
      const Color(0xFF39C6B4).withValues(alpha: dark ? 0.34 : 0.30),
    );

    final gridPaint = Paint()
      ..color = ink.withValues(alpha: dark ? 0.14 : 0.10)
      ..strokeWidth = 1.0;
    const step = 22.0;
    for (double x = 0; x < size.width; x += step) {
      canvas.drawLine(Offset(x, 0), Offset(x, size.height), gridPaint);
    }
    for (double y = 0; y < size.height; y += step) {
      canvas.drawLine(Offset(0, y), Offset(size.width, y), gridPaint);
    }

    final tp = TextPainter(
      text: TextSpan(
        text: 'DSH · LIQUID GLASS · REFRACTION',
        style: TextStyle(
          fontSize: 16,
          fontWeight: FontWeight.w800,
          letterSpacing: 2.0,
          color: ink.withValues(alpha: dark ? 0.22 : 0.16),
        ),
      ),
      textDirection: TextDirection.ltr,
    )..layout();
    for (final y in [20.0, 70.0, 120.0]) {
      tp.paint(canvas, Offset((size.width - tp.width) / 2, y));
    }
    tp.dispose();
  }

  @override
  bool shouldRepaint(_PreviewPatternPainter old) =>
      old.primary != primary || old.secondary != secondary || old.ink != ink || old.dark != dark;
}

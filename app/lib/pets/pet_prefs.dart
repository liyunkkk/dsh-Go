// 宠物设置 (docs/design/pets.md §2.1, §7), kept in SharedPreferences like the
// other appearance settings: which pet (or none), its size, quiet mode, where
// it stands, and 「藏起来 1 小时」. The overlay keeps its own switches natively.

import 'package:flutter/foundation.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../performance/performance_state.dart';
import 'pet_library.dart';
import 'pet_state.dart';

/// The pets that ship with the app, in picker order.
const builtInPets = ['deepy-whale', 'whale-girl', 'pink-fish'];

/// The default pet.
const defaultPetId = 'deepy-whale';

@immutable
class PetPrefs {
  const PetPrefs({
    this.packId = defaultPetId,
    this.packExplicit = true,
    this.followHost = false,
    this.size = PetSize.medium,
    this.customHeight = 30,
    this.quiet = false,
    this.position = defaultPosition,
    this.hiddenUntil,
    this.overlayOpacity = 100,
    this.fade = true,
    this.animateIdle = false,
    this.autoTuck = true,
    this.screenshotHere = false,
    this.loaded = false,
  });

  /// Where a new pet stands: a quarter along its perch, clear of the
  /// jump-to-bottom key on the right.
  static const defaultPosition = 0.25;

  /// The chosen pet, or [noPetId] (「不显示」).
  final String packId;
  final bool packExplicit;
  final bool followHost;
  final PetSize size;

  /// 自定义's body height, dp, within [PetSize.customMin]–[PetSize.customMax].
  /// Kept while a preset is chosen, so going back to 自定义 finds it again.
  final double customHeight;

  /// The body height to draw at, dp.
  double get bodyHeight => size == PetSize.custom ? customHeight : size.bodyHeight;

  /// 「安静模式」: moves only, no bubbles.
  final bool quiet;

  /// Where its foot stands along its perch, as a share of the perch's width.
  final double position;

  /// 「藏起来 1 小时」 until then.
  final DateTime? hiddenUntil;
  /// Android pet window opacity in percent, before the optional idle fade.
  final int overlayOpacity;

  /// 「闲着时变淡」: out of the app, the pet (or her float) fades back when nothing goes on.
  final bool fade;
  final bool animateIdle;
  final bool autoTuck;
  final bool screenshotHere;
  final bool loaded;

  bool get enabled => packId != noPetId;

  bool hiddenAt(DateTime now) => hiddenUntil != null && hiddenUntil!.isAfter(now);

  PetPrefs copyWith({
    String? packId,
    bool? packExplicit,
    bool? followHost,
    PetSize? size,
    double? customHeight,
    bool? quiet,
    double? position,
    DateTime? hiddenUntil,
    bool clearHidden = false,
    int? overlayOpacity,
    bool? fade,
    bool? animateIdle,
    bool? autoTuck,
    bool? screenshotHere,
    bool? loaded,
  }) => PetPrefs(
    packId: packId ?? this.packId,
    packExplicit: packExplicit ?? this.packExplicit,
    followHost: followHost ?? this.followHost,
    size: size ?? this.size,
    customHeight: customHeight ?? this.customHeight,
    quiet: quiet ?? this.quiet,
    position: position ?? this.position,
    hiddenUntil: clearHidden ? null : (hiddenUntil ?? this.hiddenUntil),
    overlayOpacity: overlayOpacity ?? this.overlayOpacity,
    fade: fade ?? this.fade,
    animateIdle: animateIdle ?? this.animateIdle,
    autoTuck: autoTuck ?? this.autoTuck,
    screenshotHere: screenshotHere ?? this.screenshotHere,
    loaded: loaded ?? this.loaded,
  );

  @override
  bool operator ==(Object other) =>
      other is PetPrefs &&
      other.packId == packId &&
      other.packExplicit == packExplicit &&
      other.followHost == followHost &&
      other.size == size &&
      other.customHeight == customHeight &&
      other.quiet == quiet &&
      other.position == position &&
      other.hiddenUntil == hiddenUntil &&
      other.overlayOpacity == overlayOpacity &&
      other.fade == fade &&
      other.animateIdle == animateIdle &&
      other.autoTuck == autoTuck &&
      other.screenshotHere == screenshotHere &&
      other.loaded == loaded;

  @override
  int get hashCode => Object.hash(
    packId,
    packExplicit,
    followHost,
    size,
    customHeight,
    quiet,
    position,
    hiddenUntil,
    overlayOpacity,
    fade,
    animateIdle,
    autoTuck,
    screenshotHere,
    loaded,
  );
}

class PetPrefsController extends Notifier<PetPrefs> {
  static const keys = (
    pack: 'pet.pack',
    followHost: 'pet.follow_host',
    size: 'pet.size',
    customHeight: 'pet.custom_height',
    quiet: 'pet.quiet',
    position: 'pet.position',
    hidden: 'pet.hidden_until',
    overlayOpacity: 'pet.overlay_opacity',
    fade: 'pet.overlay_fade',
    animateIdle: 'pet.overlay_animate_idle',
    autoTuck: 'pet.overlay_auto_tuck',
    screenshotHere: 'pet.screenshot_here',
  );

  late Future<void> _loaded;
  Future<void> get ready => _loaded;

  @override
  PetPrefs build() {
    ref.listen(performanceDefaultsProvider.select((p) => p.petEnabled), (_, next) {
      if (!state.packExplicit) state = state.copyWith(packId: next ? defaultPetId : noPetId);
    });
    _loaded = _load();
    return const PetPrefs(packExplicit: false);
  }

  // Some preference stores return whole numbers as int, even for double settings.
  static double? _readDouble(SharedPreferences prefs, String key) => switch (prefs.get(key)) {
    num value => value.toDouble(),
    _ => null,
  };

  Future<void> _load() async {
    try {
      final prefs = await SharedPreferences.getInstance();
      if (!ref.mounted) return;
      await performanceReady(ref);
      if (!ref.mounted) return;
      final pack = prefs.getString(keys.pack);
      // A brought pet stays chosen; removing it here picks the default
      // (UserPetsController.remove).
      final explicit = pack == noPetId || builtInPets.contains(pack) || (pack != null && isUserPet(pack));
      final hidden = prefs.getInt(keys.hidden);
      state = PetPrefs(
        packId: explicit
            ? pack!
            : ref.read(performanceDefaultsProvider).petEnabled
            ? defaultPetId
            : noPetId,
        packExplicit: explicit,
        followHost: prefs.getBool(keys.followHost) ?? false,
        size: PetSize.fromName(prefs.getString(keys.size)),
        customHeight: _customHeight(_readDouble(prefs, keys.customHeight)),
        quiet: prefs.getBool(keys.quiet) ?? false,
        position: (_readDouble(prefs, keys.position) ?? PetPrefs.defaultPosition).clamp(0.0, 1.0),
        hiddenUntil: hidden == null ? null : DateTime.fromMillisecondsSinceEpoch(hidden),
        overlayOpacity: (prefs.getInt(keys.overlayOpacity) ?? 100).clamp(5, 100),
        fade: prefs.getBool(keys.fade) ?? true,
        animateIdle: prefs.getBool(keys.animateIdle) ?? false,
        autoTuck: prefs.getBool(keys.autoTuck) ?? true,
        screenshotHere: prefs.getBool(keys.screenshotHere) ?? false,
        loaded: true,
      );
    } catch (_) {
      // No preferences backend (tests): defaults.
      if (ref.mounted) state = state.copyWith(loaded: true);
    }
  }

  /// Applies once the stored values are in, so a late load can't undo a change.
  Future<void> _save(PetPrefs Function(PetPrefs) apply, Future<void> Function(SharedPreferences) write) async {
    await _loaded;
    if (!ref.mounted) return;
    state = apply(state);
    try {
      await write(await SharedPreferences.getInstance());
    } catch (_) {
      // Kept for this run only.
    }
  }

  /// Choosing a pet by hand takes precedence over the host and unhides it.
  Future<void> setPack(String id) =>
      _save((s) => s.copyWith(packId: id, packExplicit: true, followHost: false, clearHidden: true), (p) async {
        await Future.wait([p.setString(keys.pack, id), p.remove(keys.hidden), p.remove(keys.followHost)]);
      });

  Future<void> setFollowHost(bool follow) =>
      _save((s) => s.copyWith(followHost: follow), (p) => p.setBool(keys.followHost, follow));

  /// The pet changed for the person, not by them (theirs is being removed):
  /// unlike [setPack], 「藏起来 1 小时」 stays as it was.
  Future<void> replacePack(String id) =>
      _save((s) => s.copyWith(packId: id, packExplicit: true), (p) => p.setString(keys.pack, id));

  /// First run's 「桌宠与悬浮窗」 was picked: the default pet, unless a pet
  /// (or 「不显示」) was chosen already. Without it a light phone, whose
  /// default is no pet, would turn on 「App 外显示」 with nothing to show.
  Future<void> adoptDefault() async {
    await _loaded;
    if (!ref.mounted || state.packExplicit) return;
    await setPack(defaultPetId);
  }

  Future<void> setSize(PetSize v) => _save((s) => s.copyWith(size: v), (p) => p.setString(keys.size, v.name));

  /// 自定义's height, dp; clamped to its range.
  Future<void> setCustomHeight(double dp) {
    final h = _customHeight(dp);
    return _save((s) => s.copyWith(customHeight: h), (p) => p.setDouble(keys.customHeight, h));
  }

  static double _customHeight(double? dp) =>
      dp == null || !dp.isFinite ? 30 : dp.clamp(PetSize.customMin, PetSize.customMax).toDouble();
  Future<void> setQuiet(bool v) => _save((s) => s.copyWith(quiet: v), (p) => p.setBool(keys.quiet, v));
  Future<void> setScreenshotHere(bool v) =>
      _save((s) => s.copyWith(screenshotHere: v), (p) => p.setBool(keys.screenshotHere, v));
  Future<void> setOverlayOpacity(int percent) => _save(
    (s) => s.copyWith(overlayOpacity: percent),
    (p) => p.setInt(keys.overlayOpacity, percent),
  );

  Future<void> setAnimateIdle(bool v) =>
      _save((s) => s.copyWith(animateIdle: v), (p) => p.setBool(keys.animateIdle, v));
  Future<void> setAutoTuck(bool v) => _save((s) => s.copyWith(autoTuck: v), (p) => p.setBool(keys.autoTuck, v));
  Future<void> setFade(bool v) => _save((s) => s.copyWith(fade: v), (p) => p.setBool(keys.fade, v));
  Future<void> setPosition(double v) {
    final x = v.clamp(0.0, 1.0);
    return _save((s) => s.copyWith(position: x), (p) => p.setDouble(keys.position, x));
  }

  /// 「藏起来 1 小时」.
  Future<void> hideUntil(DateTime until) =>
      _save((s) => s.copyWith(hiddenUntil: until), (p) => p.setInt(keys.hidden, until.millisecondsSinceEpoch));

  Future<void> unhide() => _save((s) => s.copyWith(clearHidden: true), (p) => p.remove(keys.hidden));
}

final petPrefsProvider = NotifierProvider<PetPrefsController, PetPrefs>(PetPrefsController.new);

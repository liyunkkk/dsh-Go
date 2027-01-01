// Voice preferences for Agent read-aloud, speech recognition and calls.

import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../secrets/secure_storage.dart';
import 'speech_audio.dart';
import 'voice_source.dart';

/// Null until the persisted preferences and secure credentials have been read.
class SpeechVoiceSettingsController extends Notifier<SpeechVoiceSettings?> {
  static const _secure = FlutterSecureStorage(
    aOptions: AppSecureStorage.androidOptions,
    mOptions: AppSecureStorage.macKeychain,
  );
  static const _plainKey = 'speech_voice_v1';
  static const _openaiKeyKey = 'speech_voice_openai_key';
  static const _headersKey = 'speech_voice_custom_headers';
  static const _presetKeysKey = 'speech_voice_preset_keys';

  SpeechVoiceSettings get defaults => const SpeechVoiceSettings(source: SpeechVoiceSource.deepseek);

  @override
  SpeechVoiceSettings? build() {
    _loaded = _load();
    return null;
  }

  late Future<void> _loaded;
  Future<void> _secureWrites = Future<void>.value();

  /// The settings once they have been read (the defaults when nothing could be).
  Future<SpeechVoiceSettings> ready() async {
    await _loaded;
    return state ?? defaults;
  }

  Future<void> _load() async {
    try {
      final prefs = await SharedPreferences.getInstance();
      final raw = prefs.getString(_plainKey);
      var settings = SpeechVoiceSettings.fromPlain(
        raw == null ? null : jsonDecode(raw),
        defaults: defaults,
      );
      try {
        final keys = await _secure.read(key: _presetKeysKey);
        final decoded = keys == null ? null : jsonDecode(keys);
        settings = settings.copyWith(
          openaiKey: await _secure.read(key: _openaiKeyKey) ?? '',
          customHeaders: await _secure.read(key: _headersKey) ?? '',
          presetKeys: {
            if (decoded is Map)
              for (final MapEntry(:key, :value) in decoded.entries)
                if (key is String && value is String) key: value,
          },
        );
      } on Object {
        // No secure storage (tests, a broken keystore): no keys, nothing else lost.
      }
      if (ref.mounted && state == null) state = settings;
    } on Object {
      if (ref.mounted && state == null) state = defaults;
    }
  }

  Future<void> update(SpeechVoiceSettings next) async {
    if (!ref.mounted) return;
    final before = state;
    state = next;
    // Quick edits and the page's final microtask must reach the keychain in order.
    final secrets = _secureWrites = _secureWrites.then((_) => _saveSecrets(before, next));
    final prefs = await SharedPreferences.getInstance();
    await prefs.setString(_plainKey, jsonEncode(next.plain()));
    await secrets;
  }

  Future<void> _saveSecrets(SpeechVoiceSettings? before, SpeechVoiceSettings next) async {
    try {
      if (before?.openaiKey != next.openaiKey) await _secure.write(key: _openaiKeyKey, value: next.openaiKey);
      if (before?.customHeaders != next.customHeaders) await _secure.write(key: _headersKey, value: next.customHeaders);
      if (!mapEquals(before?.presetKeys, next.presetKeys)) {
        await _secure.write(key: _presetKeysKey, value: jsonEncode(next.presetKeys));
      }
    } on Object {
      // Kept for this run only.
    }
  }
}

final speechVoiceSettingsProvider = NotifierProvider<SpeechVoiceSettingsController, SpeechVoiceSettings?>(
  SpeechVoiceSettingsController.new,
);

// ── Cloud recognizer ───────────────────────────────────────────────────────

/// An OpenAI-compatible `/audio/transcriptions` service (OpenAI's Whisper,
/// SiliconFlow's SenseVoice, Groq, most self-hosted Whisper servers).
class CloudAsrSettings {
  const CloudAsrSettings({this.base = '', this.key = '', this.model = ''});

  final String base;
  final String key;
  final String model;

  bool get configured => base.trim().isNotEmpty && model.trim().isNotEmpty;

  CloudAsrSettings copyWith({String? base, String? key, String? model}) =>
      CloudAsrSettings(base: base ?? this.base, key: key ?? this.key, model: model ?? this.model);
}

class CloudAsrController extends Notifier<CloudAsrSettings> {
  static const _plainKey = 'speech_asr_cloud_v1';
  static const _secretKey = 'speech_asr_cloud_key';
  static const _secure = AppSecureStorage();
  late Future<void> _loaded;

  @override
  CloudAsrSettings build() {
    _loaded = _load();
    return const CloudAsrSettings();
  }

  Future<void> _load() async {
    try {
      final prefs = await SharedPreferences.getInstance();
      final raw = prefs.getString(_plainKey);
      final json = raw == null ? null : jsonDecode(raw);
      var next = CloudAsrSettings(
        base: json is Map && json['base'] is String ? json['base'] as String : '',
        model: json is Map && json['model'] is String ? json['model'] as String : '',
      );
      try {
        next = next.copyWith(key: await _secure.read(key: _secretKey) ?? '');
      } on Object {
        // No keystore here: no key, nothing else lost.
      }
      if (ref.mounted) state = next;
    } on Object {
      // Unreadable: empty for this run.
    }
  }

  Future<CloudAsrSettings> ready() async {
    await _loaded;
    return state;
  }

  Future<void> update(CloudAsrSettings next) async {
    await _loaded;
    if (!ref.mounted) return;
    final before = state;
    state = next;
    final prefs = await SharedPreferences.getInstance();
    await prefs.setString(_plainKey, jsonEncode({'base': next.base.trim(), 'model': next.model.trim()}));
    if (before.key != next.key) {
      try {
        await _secure.write(key: _secretKey, value: next.key.trim());
      } on Object {
        // Kept for this run only.
      }
    }
  }
}

final cloudAsrProvider = NotifierProvider<CloudAsrController, CloudAsrSettings>(CloudAsrController.new);

// ── Calls ──────────────────────────────────────────────────────────────────

/// Unknown saved backdrop values fall back to the default sea view.
enum CallBackdrop { sea, image }

/// The light in the middle of a call: the glass orb (the default), or
/// Libraries.dev's voice ring (a glassy ribbon in the theme's colours) or its single grey line.
enum CallVisual { ring, mono, glass }

class CallSettings {
  const CallSettings({
    this.showInput = true,
    this.offlineDictation = false,
    this.showCall = true,
    this.bargeIn = true,
    this.spoken = true,
    this.speaker = true,
    this.backdrop = CallBackdrop.sea,
    this.image = '',
    this.cue = true,
    this.visual = CallVisual.glass,
    this.pause = CallPause.normal,
    this.background = true,
    this.idleMinutes = 0,
    this.volumeGate = false,
  });

  /// Hide entry points independently of the chosen recognizer and call preferences.
  final bool showInput;
  final bool showCall;

  /// Android composer only. Calls keep the separately selected recognizer.
  final bool offlineDictation;

  /// Speaking over her stops her (else what is said while she talks is ignored).
  final bool bargeIn;

  /// Each message of a call asks for a short, spoken answer without formatting.
  final bool spoken;

  /// Starts on the loudspeaker (a headset always wins).
  final bool speaker;
  final CallBackdrop backdrop;

  /// The picture for [CallBackdrop.image]: a copy this app keeps ('' for none).
  final String image;

  /// A soft chime when an answer is slow to start.
  final bool cue;

  /// The light in the middle.
  final CallVisual visual;

  /// How long a pause ends what the person says.
  final CallPause pause;

  /// Keep the voice call running when the app goes to the background or screen locks.
  final bool background;

  /// Zero leaves hang-up to the caller.
  static const idleChoices = [0, 5, 10, 30, 60];
  final int idleMinutes;

  /// Android only. Select the existing volume gate at the start of a call.
  final bool volumeGate;

  CallSettings copyWith({
    bool? showInput,
    bool? offlineDictation,
    bool? showCall,
    bool? bargeIn,
    bool? spoken,
    bool? speaker,
    CallBackdrop? backdrop,
    String? image,
    bool? cue,
    CallVisual? visual,
    CallPause? pause,
    bool? background,
    int? idleMinutes,
    bool? volumeGate,
  }) => CallSettings(
    showInput: showInput ?? this.showInput,
    offlineDictation: offlineDictation ?? this.offlineDictation,
    showCall: showCall ?? this.showCall,
    bargeIn: bargeIn ?? this.bargeIn,
    spoken: spoken ?? this.spoken,
    speaker: speaker ?? this.speaker,
    backdrop: backdrop ?? this.backdrop,
    image: image ?? this.image,
    cue: cue ?? this.cue,
    visual: visual ?? this.visual,
    pause: pause ?? this.pause,
    background: background ?? this.background,
    idleMinutes: idleMinutes ?? this.idleMinutes,
    volumeGate: volumeGate ?? this.volumeGate,
  );
}

class CallSettingsController extends Notifier<CallSettings> {
  static const _key = 'speech_call_v1';
  late Future<void> _loaded;

  @override
  CallSettings build() {
    _loaded = _load();
    return const CallSettings();
  }

  Future<void> _load() async {
    try {
      final prefs = await SharedPreferences.getInstance();
      final raw = prefs.getString(_key);
      final json = raw == null ? null : jsonDecode(raw);
      if (json is! Map || !ref.mounted) return;
      state = CallSettings(
        showInput: json['showInput'] != false,
        offlineDictation: json['offlineDictation'] == true,
        showCall: json['showCall'] != false,
        bargeIn: json['bargeIn'] != false,
        spoken: json['spoken'] != false,
        speaker: json['speaker'] != false,
        backdrop: CallBackdrop.values.asNameMap()[json['backdrop']] ?? CallBackdrop.sea,
        image: json['image'] is String ? json['image'] as String : '',
        cue: json['cue'] != false,
        visual: CallVisual.values.asNameMap()[json['visual']] ?? CallVisual.glass,
        pause: CallPause.values.asNameMap()[json['pause']] ?? CallPause.normal,
        background: json['background'] != false,
        volumeGate: json['volumeGate'] == true,
        idleMinutes: switch (json['idleMinutes']) {
          final int value when CallSettings.idleChoices.contains(value) => value,
          _ => 0,
        },
      );
    } on Object {
      // Defaults for this run.
    }
  }

  /// The settings once the saved ones have been read.
  Future<CallSettings> ready() async {
    await _loaded;
    return state;
  }

  /// [change] applied to the saved settings once they are in (not to the
  /// defaults shown before then).
  Future<void> edit(CallSettings Function(CallSettings saved) change) async {
    await _loaded;
    // Applied and taken in at once: another edit waiting too sees this one.
    if (ref.mounted) await _keep(change(state));
  }

  Future<void> update(CallSettings next) async {
    // After the saved settings are in: they never overwrite a change made meanwhile.
    await _loaded;
    if (ref.mounted) await _keep(next);
  }

  Future<void> _keep(CallSettings next) async {
    state = next;
    final prefs = await SharedPreferences.getInstance();
    await prefs.setString(
      _key,
      jsonEncode({
        'showInput': next.showInput,
        'offlineDictation': next.offlineDictation,
        'showCall': next.showCall,
        'bargeIn': next.bargeIn,
        'spoken': next.spoken,
        'speaker': next.speaker,
        'backdrop': next.backdrop.name,
        'image': next.image,
        'cue': next.cue,
        'visual': next.visual.name,
        'pause': next.pause.name,
        'background': next.background,
        'idleMinutes': next.idleMinutes,
        'volumeGate': next.volumeGate,
      }),
    );
  }
}

final callSettingsProvider = NotifierProvider<CallSettingsController, CallSettings>(CallSettingsController.new);

// System TTS and encoded audio playback for Agent read-aloud, calls and voice previews.

import 'dart:async';
import 'dart:collection';
import 'dart:io';

import 'package:clock/clock.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:http/http.dart' as http;
import 'package:path_provider/path_provider.dart';

import '../app_platform.dart';
import '../l10n/l10n.dart';
import '../state/android_features.dart' show operatingSystemProvider;
import 'deepseek_speech.dart';
import 'speech_audio.dart';
import 'speech_out.dart';
import 'voice_source.dart';

enum SpeechVoiceEventType {
  start,
  range,
  done,
  stopped,
  error,

  /// The external voice failed for this sentence; the phone's own reads it.
  fallback,
}

class SpeechVoiceEvent {
  const SpeechVoiceEvent(this.type, this.id, {this.start, this.end, this.loudness});

  final SpeechVoiceEventType type;
  final String id;

  /// For [SpeechVoiceEventType.range]: the characters being spoken now.
  final int? start;
  final int? end;

  /// Normalized playback levels at 40 ms intervals for fetched WAV clips.
  final List<double>? loudness;
}

/// The native side, as it is.
class SpeechOutputChannel {
  SpeechOutputChannel([MethodChannel? channel]) : _channel = channel ?? const MethodChannel('dsh/speech_output') {
    _channel.setMethodCallHandler(_heard);
  }

  final MethodChannel _channel;
  final _events = StreamController<SpeechVoiceEvent>.broadcast();

  static const pitch = 1.12;
  static const rate = 1.0;

  Stream<SpeechVoiceEvent> get events => _events.stream;

  Future<void> _heard(MethodCall call) async {
    if (call.method != 'event') return;
    final args = call.arguments;
    if (args is! Map) return;
    final type = SpeechVoiceEventType.values.asNameMap()[args['type']];
    final id = args['id'];
    if (type == null || id is! String) return;
    _events.add(
      SpeechVoiceEvent(type, id, start: (args['start'] as num?)?.toInt(), end: (args['end'] as num?)?.toInt()),
    );
  }

  /// Whether the phone's engine can speak [language] (starting it the first time).
  Future<bool> ready({String? language}) async {
    final locale = appOperatingSystem == 'ohos' ? AppLocale.zhCN : AppLocale.current;
    try {
      return await _channel.invokeMethod<bool>('ready', {'language': language ?? locale.toLanguageTag()}) ?? false;
    } on Object {
      return false;
    }
  }

  /// Queues [text] under [id] in the phone's voice, or replaces what it is saying with [flush].
  Future<bool> speak(String id, String text, {bool flush = false, bool call = false}) async {
    try {
      return await _channel.invokeMethod<bool>('speak', {
            'id': id,
            'text': text,
            'flush': flush,
            'pitch': pitch,
            'rate': rate,
            if (call) 'call': true,
          }) ??
          false;
    } on Object {
      return false;
    }
  }

  /// Plays one fetched sentence from [path] under [id].
  Future<bool> play(String id, String path, {bool call = false}) async {
    try {
      return await _channel.invokeMethod<bool>('play', {'id': id, 'path': path, if (call) 'call': true}) ?? false;
    } on Object {
      return false;
    }
  }

  Future<void> stop() async {
    try {
      await _channel.invokeMethod<void>('stop');
    } on Object {
      // Nothing was speaking, or there is no engine.
    }
  }

  void dispose() {
    _channel.setMethodCallHandler(null);
    unawaited(_events.close());
  }
}

final speechOutputChannelProvider = Provider<SpeechOutputChannel>((ref) {
  final voice = SpeechOutputChannel();
  ref.onDispose(voice.dispose);
  return voice;
});

/// Where fetched requests go out, and where their audio waits to be played; tests answer both.
final speechVoiceClientProvider = Provider<http.Client Function()>((ref) => http.Client.new);
final speechVoiceFolderProvider = Provider<Future<Directory> Function()>((ref) => getTemporaryDirectory);

class _Line {
  _Line(this.id, this.text, this.generation, this.audio, this.call, this.beforePlay);

  final String id;
  final String text;
  final int generation;
  final Future<SpeechVoiceAudio?> audio;
  final bool call;
  final Future<void> Function()? beforePlay;
}

// A configured HTTP voice can answer with a second URL. A late response from
// a closed transport must not start a new request for an abandoned sentence.
class _VoiceDownload extends http.BaseClient {
  _VoiceDownload(this.client);

  final http.Client client;
  final cancelled = Completer<void>();
  bool _closed = false;

  @override
  Future<http.StreamedResponse> send(http.BaseRequest request) {
    if (_closed) throw const SpeechVoiceError('cancelled');
    return client.send(request);
  }

  void cancel() {
    cancelled.complete();
    close();
  }

  @override
  void close() {
    if (_closed) return;
    _closed = true;
    client.close();
  }
}

/// External sentences are prefetched and played in order. If a clip fails,
/// the system synthesizer reads that sentence when it is available.
class SpeechSpeaker {
  SpeechSpeaker(
    this._voice,
    this._client,
    this._folder, [
    this._deepseek,
    this._ohosCall,
    this._ohosOutput,
  ]) {
    _native = _voice.events.listen(_heard);
  }

  final SpeechOutputChannel _voice;
  final http.Client Function() _client;
  final Future<Directory> Function() _folder;

  /// Who pays for DeepSeek's voice, asked per sentence (an account may sign in or out).
  final DeepSeekSpeechResolver? _deepseek;
  // OH owns the active output; on Android each queued line carries its call route.
  final bool Function()? _ohosCall;
  final Object? Function()? _ohosOutput;
  late final StreamSubscription<SpeechVoiceEvent> _native;
  final _events = StreamController<SpeechVoiceEvent>.broadcast();

  SpeechVoiceSettings _settings = const SpeechVoiceSettings();
  final _stops = StreamController<void>.broadcast(sync: true);
  bool _phoneReady = false;
  Future<void> _phoneLines = Future.value();
  Future<void> _customDownloads = Future.value();
  ({Duration delay, Stopwatch timer})? _customLimit;
  int _generation = 0;
  static int _previews = 0;
  bool _pumping = false;
  final _queue = Queue<_Line>();
  final _downloads = <_VoiceDownload>{};
  final _ends = <String, Completer<void>>{};
  final _loudness = <String, List<double>>{};
  final _files = <String, File>{};
  var _cut = Completer<void>();

  /// Why the last fetched sentence failed, for the settings page.
  String? lastError;

  Stream<SpeechVoiceEvent> get events => _events.stream;

  /// A preview or another caller can stop a sentence before native playback knows its ID.
  Stream<void> get stops => _stops.stream;

  /// The settings to speak with from now on; a different source cuts what is under way.
  set settings(SpeechVoiceSettings next) {
    if (next.source != _settings.source ||
        (next.source == SpeechVoiceSource.preset && next.preset != _settings.preset) ||
        (next.source == SpeechVoiceSource.custom &&
            (next.customUrl != _settings.customUrl ||
                next.customPost != _settings.customPost ||
                next.customHeaders != _settings.customHeaders ||
                next.customBody != _settings.customBody ||
                next.customField != _settings.customField))) {
      stop();
    }
    _settings = next;
  }

  /// Whether [next] can speak now: the engine for the phone's voice; for an
  /// external one, that it is filled in (and the phone's voice warms up as its stand-in).
  Future<bool> ready(SpeechVoiceSettings next) async {
    settings = next;
    if (next.source == SpeechVoiceSource.system) return _phoneReady = await _voice.ready();
    if (next.systemFallback) unawaited(warmPhone());
    if (next.source == SpeechVoiceSource.deepseek) {
      final speech = await _deepseek?.call();
      speech?.close();
      return speech != null;
    }
    return next.configured;
  }

  /// Warms the system engine without interrupting playback.
  Future<bool> warmPhone() async => _phoneReady = await _voice.ready();

  /// Queues a sentence, optionally replacing the current queue.
  void speak(String id, String text, {bool flush = false, bool call = false, Future<void> Function()? beforePlay}) {
    if (flush) stop();
    if (_settings.source == SpeechVoiceSource.system) {
      // In order, each after the engine is up; a line it won't take ends as
      // an error, or whoever waits for its end would wait for good.
      final generation = _generation;
      final forCall = _ohosCall?.call() ?? call;
      final ohosOutput = _ohosOutput?.call();
      _phoneLines = _phoneLines.then((_) async {
        if (generation != _generation) return;
        if (!_phoneReady) await warmPhone();
        if (generation != _generation) return;
        if (beforePlay != null) await beforePlay();
        if (generation != _generation || (_ohosOutput != null && !identical(ohosOutput, _ohosOutput()))) return;
        final accepted = await _voice.speak(id, text, flush: flush, call: forCall);
        if (!accepted && generation == _generation && !_events.isClosed) {
          _events.add(SpeechVoiceEvent(SpeechVoiceEventType.error, id));
        }
      });
      return;
    }
    _queue.add(_Line(id, text, _generation, _fetch(_settings, text), call, beforePlay));
    unawaited(_pump());
  }

  /// Silence now: nothing queued plays, nothing on its way is waited for.
  void stop() {
    _generation++;
    // A retired native admission can answer after the next generation has started.
    _phoneLines = Future.value();
    _customDownloads = Future.value();
    _customLimit = null;
    _queue.clear();
    for (final download in _downloads) {
      download.cancel();
    }
    _downloads.clear();
    for (final end in _ends.values) {
      if (!end.isCompleted) end.complete();
    }
    _ends.clear();
    if (!_cut.isCompleted) _cut.complete();
    _cut = Completer<void>();
    if (!_stops.isClosed) _stops.add(null);
    unawaited(_voice.stop());
  }

  /// Says [text] with [next] at once, for the person to hear what they set up.
  /// Null when it played; else why not.
  Future<String?> preview(SpeechVoiceSettings next, String text) async {
    settings = next;
    stop();
    final generation = _generation;
    final id = 'preview-${++_previews}';
    if (next.source == SpeechVoiceSource.system) {
      final ready = await _voice.ready();
      if (generation != _generation) return 'cancelled';
      if (!ready) return 'no-phone-voice';
      final accepted = await _voice.speak(id, text, flush: true);
      if (generation != _generation) return 'cancelled';
      return accepted ? null : 'no-phone-voice';
    }
    if (!next.configured) return 'not-set-up';
    try {
      final audio = await _download(next, text);
      if (generation != _generation) return 'cancelled';
      final file = await _write(id, audio);
      _files[id] = file;
      if (generation != _generation) return 'cancelled';
      final accepted = await _voice.play(id, file.path);
      if (generation != _generation) return 'cancelled';
      return accepted ? null : 'cannot play ${audio.ext}';
    } on SpeechVoiceError catch (error) {
      return generation == _generation ? error.reason : 'cancelled';
    } finally {
      // Android has opened the descriptor and iOS has loaded the clip before
      // play answers. A refusal or a later stop may send no terminal event.
      _finish(id);
    }
  }

  Future<SpeechVoiceAudio?> _fetch(SpeechVoiceSettings settings, String text) async {
    final generation = _generation;
    // Custom endpoints may reject concurrent synthesis. Prefetch while the
    // previous clip plays, but never submit two sentences simultaneously.
    Completer<void>? downloaded;
    if (settings.source == SpeechVoiceSource.custom) {
      final previous = _customDownloads;
      downloaded = Completer<void>();
      _customDownloads = downloaded.future;
      await previous;
    }
    try {
      if (generation != _generation) return null;
      final limit = _customLimit;
      if (downloaded != null && limit != null) {
        final remaining = limit.delay - limit.timer.elapsed;
        if (remaining > speechVoiceTimeout) return null;
        if (remaining > Duration.zero) {
          await _cut.future.timeout(remaining, onTimeout: () {});
          if (generation != _generation) return null;
        }
        _customLimit = null;
      }
      final audio = await _download(settings, text);
      if (generation == _generation) lastError = null;
      return audio;
    } on SpeechVoiceError catch (error) {
      if (generation == _generation) {
        lastError = error.reason;
        final delay = error.retryAfter;
        if (downloaded != null && delay != null) {
          _customLimit = (delay: delay, timer: clock.stopwatch()..start());
        }
      }
      return null;
    } finally {
      downloaded?.complete();
    }
  }

  Future<SpeechVoiceAudio> _download(SpeechVoiceSettings settings, String text) async {
    if (settings.source == SpeechVoiceSource.deepseek) {
      try {
        return await fetchDeepSeekSpeechClip(settings, text, _deepseek, stopped: _stops.stream);
      } on http.ClientException catch (error) {
        throw SpeechVoiceError(error.message);
      }
    }
    final download = _VoiceDownload(_client());
    try {
      final audio = fetchSpeechVoice(settings, text, download);
      _downloads.add(download);
      return await Future.any([
        audio,
        download.cancelled.future.then<SpeechVoiceAudio>((_) => throw const SpeechVoiceError('cancelled')),
      ]);
    } on http.ClientException catch (error) {
      throw SpeechVoiceError(error.message);
    } finally {
      _downloads.remove(download);
      download.close();
    }
  }

  Future<File> _write(String id, SpeechVoiceAudio audio) async {
    final file = File('${(await _folder()).path}/speech-output-$id.${audio.ext}');
    await file.writeAsBytes(audio.bytes, flush: true);
    return file;
  }

  Future<void> _pump() async {
    if (_pumping) return;
    _pumping = true;
    try {
      while (_queue.isNotEmpty) {
        final line = _queue.removeFirst();
        if (line.generation != _generation) continue;
        final cut = _cut.future;
        SpeechVoiceAudio? audio;
        // Complete with nothing: the long-lived cut keeps every race's result
        // until the next stop, and the audio bytes shouldn't stay with it.
        await Future.any([
          line.audio.then<void>((a) {
            audio = a;
          }),
          cut,
        ]);
        if (line.generation != _generation) continue;
        final end = _ends[line.id] = Completer<void>();
        try {
          var started = false;
          if (audio case final fetched?) {
            try {
              final file = await _write(line.id, fetched);
              _files[line.id] = file;
              if (line.generation != _generation) continue;
              if (fetched.ext == 'wav') {
                if (speechWaveLevels(fetched.bytes) case final levels?) _loudness[line.id] = levels;
              }
              if (line.beforePlay case final wait?) await Future.any([wait(), cut]);
              if (line.generation != _generation) continue;
              started = await Future.any([_voice.play(line.id, file.path, call: line.call), cut.then((_) => false)]);
            } on FileSystemException {
              started = false;
            }
          }
          if (line.generation != _generation) continue;
          if (!started && _settings.systemFallback && !_phoneReady) {
            // The phone may still be starting when the first external line fails.
            await Future.any([warmPhone(), cut]);
            if (line.generation != _generation) continue;
          }
          if (!started && _settings.systemFallback && _phoneReady) {
            if (line.beforePlay case final wait?) await Future.any([wait(), cut]);
            if (line.generation != _generation) continue;
            _events.add(SpeechVoiceEvent(SpeechVoiceEventType.fallback, line.id));
            started = await Future.any([_voice.speak(line.id, line.text, call: line.call), cut.then((_) => false)]);
            if (line.generation != _generation) continue;
          }
          if (!started) {
            _events.add(SpeechVoiceEvent(SpeechVoiceEventType.error, line.id));
          } else {
            await end.future.timeout(
              const Duration(minutes: 1),
              onTimeout: () => _events.add(SpeechVoiceEvent(SpeechVoiceEventType.error, line.id)),
            );
          }
        } finally {
          _finish(line.id);
        }
      }
    } finally {
      _pumping = false;
    }
  }

  void _heard(SpeechVoiceEvent event) {
    switch (event.type) {
      case SpeechVoiceEventType.start:
        _events.add(SpeechVoiceEvent(event.type, event.id, loudness: _loudness[event.id]));
        return;
      case SpeechVoiceEventType.done || SpeechVoiceEventType.stopped || SpeechVoiceEventType.error:
        final end = _ends.remove(event.id);
        if (end != null && !end.isCompleted) end.complete();
      case SpeechVoiceEventType.range || SpeechVoiceEventType.fallback:
        break;
    }
    _events.add(event);
  }

  void _finish(String id) {
    _ends.remove(id);
    _loudness.remove(id);
    final file = _files.remove(id);
    if (file != null) unawaited(file.delete().then((_) {}, onError: (Object _) {}));
  }

  void dispose() {
    stop();
    unawaited(_native.cancel());
    unawaited(_stops.close());
    unawaited(_events.close());
  }
}

/// Reused across previews, read-aloud and calls so these share the native player.
final speechSpeakerProvider = Provider<SpeechSpeaker>((ref) {
  if (ref.watch(operatingSystemProvider) == 'ohos') {
    late final OhosSpeechSpeaker speaker;
    speaker = OhosSpeechSpeaker(
      ref.watch(deepSeekSpeechProvider),
      ref.watch(speechAudioProvider),
      SpeechSpeaker(
        ref.watch(speechOutputChannelProvider),
        ref.watch(speechVoiceClientProvider),
        ref.watch(speechVoiceFolderProvider),
        null,
        () => speaker.systemCall,
        () => speaker.systemOutput,
      ),
    );
    ref.onDispose(speaker.dispose);
    return speaker;
  }
  final speaker = SpeechSpeaker(
    ref.watch(speechOutputChannelProvider),
    ref.watch(speechVoiceClientProvider),
    ref.watch(speechVoiceFolderProvider),
    ref.watch(deepSeekSpeechProvider),
  );
  ref.onDispose(speaker.dispose);
  return speaker;
});

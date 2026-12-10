import 'dart:async';
import 'dart:io';

import 'package:dsh_app/speech/deepseek_speech.dart';
import 'package:dsh_app/speech/speaker.dart';
import 'package:dsh_app/speech/speech_out.dart';
import 'package:dsh_app/speech/voice_source.dart';
import 'package:dsh_app/state/android_features.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/testing.dart';

import 'speech_output_peer.dart';

const system = SpeechVoiceSettings(source: SpeechVoiceSource.system);
const deepseek = SpeechVoiceSettings(source: SpeechVoiceSource.deepseek);

class _Rig {
  _Rig(this.peer, String platform, this.direct) {
    container = ProviderContainer(
      overrides: [
        operatingSystemProvider.overrideWithValue(platform),
        deepSeekSpeechProvider.overrideWithValue(() async {
          resolutions++;
          return null;
        }),
        speechVoiceClientProvider.overrideWithValue(
          () => MockClient((_) async {
            throw StateError('System speech issued an HTTP request');
          }),
        ),
      ],
    );
    speaker = direct
        ? SpeechSpeaker(
            container.read(speechOutputChannelProvider),
            container.read(speechVoiceClientProvider),
            () async => Directory.systemTemp,
          )
        : container.read(speechSpeakerProvider);
    expect(speaker is OhosSpeechSpeaker, platform == 'ohos' && !direct);
    subscription = speaker.events.listen(events.add);
  }
  static Future<_Rig> start({String platform = 'ohos', bool direct = false}) async =>
      _Rig(await SpeechOutputPeer.start('system-tts-preview-rpc.mjs'), platform, direct);
  final SpeechOutputPeer peer;
  final bool direct;
  final events = <SpeechVoiceEvent>[];
  late final StreamSubscription<SpeechVoiceEvent> subscription;
  late final ProviderContainer container;
  late final SpeechSpeaker speaker;
  int resolutions = 0;
  bool disposed = false;
  void disposeProvider() {
    if (disposed) return;
    disposed = true;
    if (direct) speaker.dispose();
    container.dispose();
  }

  Future<void> close() async {
    disposeProvider();
    await subscription.cancel();
    await pumpEventQueue();
    await peer.close();
  }
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  for (final (terminal, expected, eventType) in [
    ('done', null, SpeechVoiceEventType.done),
    ('error', 'no-phone-voice', SpeechVoiceEventType.error),
    ('stopped', 'cancelled', SpeechVoiceEventType.stopped),
  ]) {
    test('OH system preview waits past acceptance and start for $terminal', () async {
      final r = await _Rig.start();
      addTearDown(r.close);
      var settled = false;
      const text = '正常的系统试听。';
      final pending = r.speaker.preview(system, text).whenComplete(() {
        settled = true;
      });
      final wire = await r.peer.admitted(voiceChannel, 'speak', text: text);
      expect(wire.result, {'value': true});
      expect(wire.args, {'id': 'system-preview-1', 'text': text, 'flush': false, 'pitch': 1.12, 'rate': 1.0});
      final state = await r.peer.request('snapshot') as Map;
      final native = ((state['engines'] as List).last['calls'] as List).single as Map;
      expect(native['nativeId'], isNot(wire.id));
      expect(native['soundChannel'], 3, reason: 'ordinary preview is not a voice call');
      expect(settled, isFalse);
      await r.peer.callback(text, 'start');
      await waitFor(() => r.events.any((e) => e.type == SpeechVoiceEventType.start && e.id == wire.id));
      expect(settled, isFalse);
      await r.peer.callback(text, terminal);
      expect(await pending.timeout(deadline), expected);
      await waitFor(() => r.events.any((e) => e.type == eventType));
      await r.peer.callback(text, terminal); // the SDK repeats a terminal; the plugin deduplicates it
      await pumpEventQueue();
      expect(r.events.map((e) => (e.id, e.type)), [(wire.id, SpeechVoiceEventType.start), (wire.id, eventType)]);
      if (terminal == 'error') expect(r.speaker.lastError, 'no-phone-voice');
      expect(r.resolutions, 0);
    });
  }

  for (final action in ['stop', 'replace-system', 'replace-deepseek', 'dispose']) {
    test('OH $action retires a successful but not yet delivered ready ACK', () async {
      final r = await _Rig.start();
      addTearDown(r.close);
      final hold = r.peer.holdNext(voiceChannel, 'ready');
      final old = r.speaker.preview(system, '旧句');
      expect((await hold.computed.future.timeout(deadline)).result, {'value': true});
      if (action == 'stop') r.speaker.stop();
      if (action == 'dispose') r.disposeProvider();
      if (action == 'replace-system') {
        final sample = r.speaker.preview(system, '新句');
        await r.peer.admitted(voiceChannel, 'speak', text: '新句');
        await r.peer.callback('新句', 'done');
        expect(await sample.timeout(deadline), isNull);
      }
      if (action == 'replace-deepseek') {
        // The PCM renderer opens, but our synthetic resolver has no credential.
        expect(await r.speaker.preview(deepseek, 'PCM').timeout(deadline), 'deepseek noCredential');
        expect(r.peer.matching(pcmChannel, 'open').single.result, {'value': true});
        expect(r.peer.matching(pcmChannel, 'write'), isEmpty);
      }
      await pumpEventQueue();
      final stops = r.peer.matching(voiceChannel, 'stop').length;
      hold.deliver();
      expect(await old.timeout(deadline), 'cancelled');
      await pumpEventQueue();
      expect(
        r.peer.matching(voiceChannel, 'speak').map((c) => c.args['text']),
        action == 'replace-system' ? ['新句'] : [],
      );
      expect(r.peer.matching(voiceChannel, 'stop'), hasLength(stops));
      expect(r.resolutions, action == 'replace-deepseek' ? 1 : 0);
    });
  }

  test('old HMS terminal and old speak ACK cannot finish or stop the replacement', () async {
    final r = await _Rig.start();
    addTearDown(r.close);
    final hold = r.peer.holdNext(voiceChannel, 'speak');
    final old = r.speaker.preview(system, '已接受的旧句');
    final oldCall = await hold.computed.future.timeout(deadline);
    expect(oldCall.result, {'value': true});
    var nextDone = false;
    final next = r.speaker.preview(system, '仍在播放的新句').whenComplete(() {
      nextDone = true;
    });
    final newCall = await r.peer.admitted(voiceChannel, 'speak', text: '仍在播放的新句');
    expect(newCall.id, isNot(oldCall.id));
    final stops = r.peer.matching(voiceChannel, 'stop').length;
    await r.peer.callback('已接受的旧句', 'done');
    hold.deliver();
    expect(await old.timeout(deadline), 'cancelled');
    await pumpEventQueue();
    expect(nextDone, isFalse);
    expect(r.peer.matching(voiceChannel, 'stop'), hasLength(stops));
    await r.peer.callback('仍在播放的新句', 'done');
    expect(await next.timeout(deadline), isNull);
    expect(r.resolutions, 0);
  });

  test('unavailable OH system TTS reports a terminal error without speaking', () async {
    final r = await _Rig.start();
    addTearDown(r.close);
    await r.peer.request('unavailable');
    expect(await r.speaker.preview(system, '无系统服务').timeout(deadline), 'no-phone-voice');
    expect(r.peer.matching(voiceChannel, 'speak'), isEmpty);
    expect(r.resolutions, 0);
  });

  for (final direct in [false, true]) {
    test('Android/default direct=$direct: cancelled ready is dropped, current speak succeeds on ACK', () async {
      final r = await _Rig.start(platform: 'android', direct: direct);
      addTearDown(r.close);
      final hold = r.peer.holdNext(voiceChannel, 'ready');
      final old = r.speaker.preview(system, '已取消的预览');
      expect((await hold.computed.future.timeout(deadline)).result, {'value': true});
      r.speaker.stop();
      hold.deliver();
      expect(await old.timeout(deadline), 'cancelled');
      expect(r.peer.matching(voiceChannel, 'speak'), isEmpty);
      expect(await r.speaker.preview(system, '默认试听').timeout(deadline), isNull);
      final accepted = r.peer.matching(voiceChannel, 'speak').single;
      expect(accepted.id, matches(RegExp(r'^preview-[1-9]\d*$')));
      expect(accepted.args, {'id': accepted.id, 'text': '默认试听', 'flush': true, 'pitch': 1.12, 'rate': 1.0});
      expect(accepted.result, {'value': true});
      expect(r.events.where((e) => e.type == SpeechVoiceEventType.done), isEmpty);
    });
  }
}

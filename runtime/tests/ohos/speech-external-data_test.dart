import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:dsh_app/speech/deepseek_speech.dart';
import 'package:dsh_app/speech/speaker.dart';
import 'package:dsh_app/speech/speech_out.dart';
import 'package:dsh_app/speech/voice_source.dart';
import 'package:dsh_app/state/android_features.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';

import 'speech_output_peer.dart';

const _system = SpeechVoiceSettings(source: SpeechVoiceSource.system);
const _deepseek = SpeechVoiceSettings(source: SpeechVoiceSource.deepseek, deepseekVoice: 'tide');
const _custom = SpeechVoiceSettings(
  source: SpeechVoiceSource.custom,
  customUrl: 'https://voice-fixture.invalid/encoded',
);
const _openai = SpeechVoiceSettings(source: SpeechVoiceSource.openai, openaiBase: 'https://voice-fixture.invalid/v1');
const _preset = SpeechVoiceSettings(
  source: SpeechVoiceSource.preset,
  preset: 'openai',
  presetKeys: {'openai': 'synthetic'},
);
const _missingCustom = SpeechVoiceSettings(source: SpeechVoiceSource.custom);
const _missingPreset = SpeechVoiceSettings(source: SpeechVoiceSource.preset);
final _pcm = Uint8List.fromList([1, 0, 2, 0, 3, 0]);

// No real HTTP client exists: every synthesis request goes to a read-only fixture
// transport. The normal provider, DirectDeepSeekSpeech serializer and channels are real.
class _Rig {
  _Rig(this.peer, this.folder, String platform, this.direct) {
    container = ProviderContainer(
      overrides: [
        operatingSystemProvider.overrideWithValue(platform),
        speechVoiceFolderProvider.overrideWithValue(() async {
          folderCalls++;
          return folder;
        }),
        speechVoiceClientProvider.overrideWithValue(encodedClient),
        deepSeekSpeechProvider.overrideWithValue(() async {
          resolutions++;
          return DirectDeepSeekSpeech(
            'synthetic',
            base: 'https://voice-fixture.invalid',
            client: () => MockClient((request) async {
              expect(request.method, 'POST');
              expect(request.url.toString(), 'https://voice-fixture.invalid/v1/tools/tts');
              pcmRequests.add(jsonDecode(request.body) as Map);
              return http.Response.bytes(pcmBytes, status);
            }),
          );
        }),
      ],
    );
    speaker = direct
        ? SpeechSpeaker(container.read(speechOutputChannelProvider), encodedClient, () async {
            folderCalls++;
            return folder;
          }, container.read(deepSeekSpeechProvider))
        : container.read(speechSpeakerProvider);
    expect(speaker is OhosSpeechSpeaker, platform == 'ohos' && !direct);
    subscription = speaker.events.listen(events.add);
  }
  static Future<_Rig> start({String platform = 'ohos', bool direct = false}) async => _Rig(
    await SpeechOutputPeer.start('speech-external-rpc.mjs'),
    await Directory.systemTemp.createTemp('dsh-speech-fixture-'),
    platform,
    direct,
  );
  final SpeechOutputPeer peer;
  final Directory folder;
  final bool direct;
  late final ProviderContainer container;
  late final SpeechSpeaker speaker;
  late final StreamSubscription<SpeechVoiceEvent> subscription;
  final pcmRequests = <Map>[], events = <SpeechVoiceEvent>[];
  int encodedRequests = 0, clients = 0, resolutions = 0, folderCalls = 0, status = 200;
  Uint8List pcmBytes = _pcm;
  http.Client encodedClient() {
    clients++;
    return MockClient((request) async {
      expect(request.url.toString(), _custom.customUrl);
      encodedRequests++;
      return http.Response.bytes(deepSeekWav(_pcm), 200, headers: {'content-type': 'audio/wav'});
    });
  }

  void noEncodedWork() {
    expect([clients, encodedRequests, folderCalls], [0, 0, 0]);
    expect(peer.matching(voiceChannel, 'play'), isEmpty);
    expect(folder.listSync(), isEmpty);
  }

  Future<void> close() async {
    if (direct) speaker.dispose();
    container.dispose();
    await subscription.cancel();
    await pumpEventQueue();
    try {
      await peer.close();
    } finally {
      await folder.delete(recursive: true);
    }
  }
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test('OH: configured and empty encoded sources cannot synthesize, play or fall back implicitly', () async {
    final r = await _Rig.start();
    addTearDown(r.close);
    expect(await r.speaker.ready(_system), isTrue); // even an available system voice is not implicit consent to switch
    for (final (name, settings, configured) in [
      ('custom', _custom, true),
      ('openai', _openai, true),
      ('preset', _preset, true),
      ('missing-custom', _missingCustom, false),
      ('missing-preset', _missingPreset, false),
    ]) {
      expect(settings.configured, configured);
      expect(await r.speaker.ready(settings), isFalse);
      expect(await r.speaker.preview(settings, name).timeout(deadline), 'unsupported voice format');
      r.speaker.speak(name, name);
      await waitFor(() => r.events.any((e) => e.id == name));
      expect(r.events.where((e) => e.id == name).map((e) => e.type), [SpeechVoiceEventType.error]);
    }
    expect(r.speaker.lastError, 'unsupported voice format');
    expect(r.peer.matching(voiceChannel, 'speak'), isEmpty);
    expect(r.peer.matching(pcmChannel, 'open'), isEmpty);
    expect(r.pcmRequests, isEmpty);
    expect(r.resolutions, 0);
    r.noEncodedWork();
  });

  for (final terminal in ['done', 'error', 'stopped']) {
    test('OH DeepSeek streams PCM and waits past end ACK for renderer $terminal', () async {
      final r = await _Rig.start();
      addTearDown(r.close);
      var settled = false;
      const text = '普通 PCM 试听。';
      final pending = r.speaker.preview(_deepseek, text).whenComplete(() {
        settled = true;
      });
      final ended = await r.peer.admitted(pcmChannel, 'end');
      final opened = r.peer.matching(pcmChannel, 'open').single;
      expect(opened.args, {'id': ended.id, 'rate': 24000, 'call': false, 'levels': false});
      expect(opened.result, {'value': true});
      expect(r.resolutions, 1);
      expect(r.pcmRequests, [
        {'text': text, 'voice_id': 'tide', 'format': 'pcm', 'filter_markdown': true},
      ]);
      final writes = r.peer.matching(pcmChannel, 'write');
      expect(writes, isNotEmpty);
      expect(writes.every((w) => w.id == ended.id && (w.result!['value'] as int) >= 0), isTrue);
      expect(writes.expand((w) => w.args['bytes'] as Uint8List), _pcm);
      expect(
        r.peer.calls
            .where((c) => c.channel == pcmChannel && ['open', 'write', 'end'].contains(c.method))
            .map((c) => c.method),
        ['open', ...List.filled(writes.length, 'write'), 'end'],
      );
      expect(settled, isFalse);
      await r.peer.renderer(ended.id, 'start');
      await waitFor(() => r.events.any((e) => e.type == SpeechVoiceEventType.start));
      expect(settled, isFalse);
      await r.peer.renderer(ended.id, terminal);
      final (reason, phase) = switch (terminal) {
        'done' => (null, SpeechVoiceEventType.done),
        'error' => ('audio output failed', SpeechVoiceEventType.error),
        _ => ('cancelled', SpeechVoiceEventType.stopped),
      };
      expect(await pending.timeout(deadline), reason);
      await waitFor(() => r.events.any((e) => e.type == phase));
      expect(r.events.map((e) => (e.id, e.type)), [('preview-1', SpeechVoiceEventType.start), ('preview-1', phase)]);
      r.noEncodedWork();
    });
  }

  test('OH empty text and a refused native PCM open end before resolver, HTTP or file work', () async {
    final r = await _Rig.start();
    addTearDown(r.close);
    expect(await r.speaker.preview(_deepseek, '  '), 'deepseek rejected');
    expect(r.peer.matching(pcmChannel, 'open'), isEmpty);
    await r.peer.request('background'); // real ordinary OH policy rejects playback off screen
    expect(await r.speaker.preview(_deepseek, '无播放器').timeout(deadline), 'deepseek protocol');
    expect(r.peer.matching(pcmChannel, 'open').single.result, {'value': false});
    expect(r.peer.matching(pcmChannel, 'write'), isEmpty);
    expect(r.resolutions, 0);
    expect(r.pcmRequests, isEmpty);
    r.noEncodedWork();
  });

  for (final (name, status, bytes, expected) in [
    ('rate limit', 429, Uint8List(0), 'deepseek rateLimited'),
    ('incomplete sample', 200, Uint8List.fromList([1]), 'deepseek protocol'),
    ('empty response', 200, Uint8List(0), 'deepseek protocol'),
  ]) {
    test('OH $name cannot turn a failed stream into completed playback', () async {
      final r = await _Rig.start();
      addTearDown(r.close);
      r.status = status;
      r.pcmBytes = bytes;
      expect(await r.speaker.preview(_deepseek, '失败测试').timeout(deadline), expected);
      expect(r.speaker.lastError, expected);
      expect(r.resolutions, 1);
      expect(r.pcmRequests, hasLength(1));
      expect(r.peer.matching(pcmChannel, 'end'), isEmpty);
      expect(r.events.where((e) => e.type == SpeechVoiceEventType.done), isEmpty);
      r.noEncodedWork();
    });
  }

  test('OH cancellation during successful but undelivered PCM open does not start a request', () async {
    final r = await _Rig.start();
    addTearDown(r.close);
    final hold = r.peer.holdNext(pcmChannel, 'open');
    final old = r.speaker.preview(_deepseek, '取消预览');
    expect((await hold.computed.future.timeout(deadline)).result, {'value': true});
    r.speaker.stop();
    hold.deliver();
    expect(await old.timeout(deadline), 'cancelled');
    // A replacement has to pass the old open/stop barrier to start synthesis.
    final next = r.speaker.preview(_deepseek, '替换预览');
    final end = await r.peer.admitted(pcmChannel, 'end');
    await r.peer.renderer(end.id, 'done');
    expect(await next.timeout(deadline), isNull);
    expect(r.pcmRequests.map((q) => q['text']), ['替换预览']);
    expect(r.resolutions, 1);
    r.noEncodedWork();
  });

  for (final direct in [false, true]) {
    test('Android/default direct=$direct: missing settings, WAV refusal and temporary-file cleanup', () async {
      final r = await _Rig.start(platform: 'android', direct: direct);
      addTearDown(r.close);
      for (final empty in [_missingCustom, _missingPreset]) {
        expect(await r.speaker.preview(empty, '尚未配置'), 'not-set-up');
      }
      r.noEncodedWork();
      expect(await r.speaker.preview(_custom, '已配置'), 'cannot play wav');
      final play = r.peer.matching(voiceChannel, 'play').single;
      expect(play.result, {'value': false});
      expect(play.fileExisted, isTrue);
      expect(play.args['path'], '${r.folder.path}/speech-output-${play.id}.wav');
      await waitFor(() => r.folder.listSync().isEmpty);
      expect([r.clients, r.encodedRequests, r.folderCalls], [1, 1, 1]);
      expect(r.pcmRequests, isEmpty);
    });
  }

  for (final cancel in [false, true]) {
    test('shared Android fallback waits for cold TTS; cancellation=$cancel', () async {
      final r = await _Rig.start(platform: 'android');
      addTearDown(r.close);
      await r.peer.request('gate-create');
      expect(await r.speaker.ready(_custom), isTrue);
      r.speaker.speak('first', '第一句');
      if (!cancel) r.speaker.speak('second', '第二句');
      await r.peer.admitted(voiceChannel, 'play');
      expect(r.peer.matching(voiceChannel, 'speak'), isEmpty);
      if (cancel) r.speaker.stop();
      await r.peer.request('release-create');
      if (cancel) {
        await r.speaker.warmPhone();
        await pumpEventQueue();
        expect(r.peer.matching(voiceChannel, 'speak'), isEmpty);
        expect(r.events.where((e) => e.type == SpeechVoiceEventType.fallback), isEmpty);
      } else {
        await r.peer.admitted(voiceChannel, 'speak', text: '第一句');
        expect(r.peer.matching(voiceChannel, 'speak').map((c) => c.id), ['first']);
        await r.peer.callback('第一句', 'done');
        await r.peer.admitted(voiceChannel, 'speak', text: '第二句');
        await r.peer.callback('第二句', 'done');
        await waitFor(() => r.events.where((e) => e.type == SpeechVoiceEventType.done).length == 2);
        for (final phase in [SpeechVoiceEventType.fallback, SpeechVoiceEventType.done]) {
          expect(r.events.where((e) => e.type == phase).map((e) => e.id), ['first', 'second']);
        }
      }
    });
  }

  test('shared Android fallback without system TTS reports each rejected id', () async {
    final r = await _Rig.start(platform: 'android');
    addTearDown(r.close);
    await r.peer.request('unavailable');
    expect(await r.speaker.ready(_custom), isTrue);
    r.speaker
      ..speak('a', '没有语音一')
      ..speak('b', '没有语音二');
    await waitFor(() => r.events.where((e) => e.type == SpeechVoiceEventType.error).length == 2);
    expect(r.events.where((e) => e.type == SpeechVoiceEventType.error).map((e) => e.id), ['a', 'b']);
    expect(r.peer.matching(voiceChannel, 'speak'), isEmpty);
    expect(r.encodedRequests, 2);
    expect(r.pcmRequests, isEmpty);
  });

  test('shared Android read-aloud falls back per id; flushing an accepted sentence drops the old queue', () async {
    final r = await _Rig.start(platform: 'android');
    addTearDown(r.close);
    expect(await r.speaker.ready(_system), isTrue);
    expect(await r.speaker.ready(_custom), isTrue);
    final hold = r.peer.holdNext(voiceChannel, 'speak');
    r.speaker
      ..speak('old-a', '已接受的旧句')
      ..speak('old-b', '尚未提交的旧句');
    expect((await hold.computed.future.timeout(deadline)).id, 'old-a');
    r.speaker.speak('new', '替换的新句', flush: true);
    hold.deliver();
    await r.peer.admitted(voiceChannel, 'speak', text: '替换的新句');
    await r.peer.callback('已接受的旧句', 'done');
    await r.peer.callback('替换的新句', 'start');
    await r.peer.callback('替换的新句', 'done');
    await waitFor(() => r.events.any((e) => e.id == 'new' && e.type == SpeechVoiceEventType.done));
    expect(r.peer.matching(voiceChannel, 'speak').map((c) => c.id), ['old-a', 'new']);
    expect(r.events.where((e) => e.type == SpeechVoiceEventType.fallback).map((e) => e.id), ['old-a', 'new']);
    expect(r.events.where((e) => e.id == 'old-b'), isEmpty);
  });
}

// JSON lines carry actual ETS method results and events on two independent
// Flutter channels. The only delay introduced here is an explicitly held ACK.
import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

const voiceChannel = 'dsh/speech_output';
const pcmChannel = 'dsh/speech';
const deadline = Duration(seconds: 10);

class NativeCall {
  NativeCall(this.channel, this.method, this.args);
  final String channel, method;
  final Map<String, Object?> args;
  Map? result;
  String get id => args['id']! as String;
  bool? fileExisted;
}

class HeldAck {
  HeldAck(this.channel, this.method);
  final String channel, method;
  final computed = Completer<NativeCall>();
  final release = Completer<void>();
  void deliver() {
    if (!release.isCompleted) release.complete();
  }
}

class SpeechOutputPeer {
  SpeechOutputPeer._(this.process) {
    process.stderr.transform(utf8.decoder).listen(errors.write);
    unawaited(_read());
    for (final name in [voiceChannel, pcmChannel]) {
      messenger.setMockMethodCallHandler(MethodChannel(name), (call) async {
        final args = Map<String, Object?>.from(call.arguments as Map? ?? {});
        final row = NativeCall(name, call.method, args);
        calls.add(row);
        if (call.method == 'play') row.fileExisted = File(args['path']! as String).existsSync();
        final hold = _hold;
        final pause = hold?.channel == name && hold?.method == call.method ? hold : null;
        if (pause != null) _hold = null;
        final result =
            await request(name == voiceChannel ? 'voice' : 'pcm', {'method': call.method, 'arguments': args}) as Map;
        row.result = result;
        if (pause != null) {
          pause.computed.complete(row);
          await pause.release.future.timeout(deadline);
        }
        if (result['missing'] == true) throw MissingPluginException('$name/${call.method}');
        if (result['error'] case final String code) throw PlatformException(code: code);
        return result['value'];
      });
    }
  }

  static Future<SpeechOutputPeer> start(String entry) async {
    final node = Platform.environment['NODE'];
    if (node == null) throw StateError('NODE must name the local Node executable');
    return SpeechOutputPeer._(await Process.start(node, [File('../runtime/tests/ohos/$entry').absolute.path]));
  }

  final Process process;
  final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  final calls = <NativeCall>[];
  final pending = <int, Completer<Object?>>{};
  final errors = StringBuffer();
  final _holds = <HeldAck>[];
  HeldAck? _hold;
  int _next = 0;

  Future<void> _read() async {
    try {
      await for (final line in process.stdout.transform(utf8.decoder).transform(const LineSplitter())) {
        final row = jsonDecode(line) as Map;
        if (row['channel'] case final String channel) {
          if (channel != voiceChannel && channel != pcmChannel) throw StateError('Unexpected $channel');
          await messenger.handlePlatformMessage(
            channel,
            const StandardMethodCodec().encodeMethodCall(MethodCall('event', row['event'])),
            (_) {},
          );
        } else {
          final reply = pending.remove(row['id']);
          if (row.containsKey('error')) {
            reply?.completeError(StateError(row['error'] as String));
          } else {
            reply?.complete(row['result']);
          }
        }
      }
    } finally {
      for (final reply in pending.values) {
        reply.completeError(StateError('Native fixture closed: $errors'));
      }
      pending.clear();
    }
  }

  Future<Object?> request(String method, [Map<String, Object?>? args]) {
    final id = ++_next, result = Completer<Object?>();
    pending[id] = result;
    process.stdin.writeln(jsonEncode({'id': id, 'method': method, 'args': ?args}));
    return result.future.timeout(deadline);
  }

  HeldAck holdNext(String channel, String method) {
    if (_hold != null) throw StateError('An ACK is already armed');
    final hold = _hold = HeldAck(channel, method);
    _holds.add(hold);
    return hold;
  }

  List<NativeCall> matching(String channel, String method) =>
      calls.where((row) => row.channel == channel && row.method == method).toList();
  Future<NativeCall> admitted(String channel, String method, {String? text}) async {
    bool matches(NativeCall r) =>
        r.channel == channel && r.method == method && r.result != null && (text == null || r.args['text'] == text);
    await waitFor(() => calls.any(matches));
    return calls.lastWhere(matches);
  }

  Future<void> callback(String text, String kind) async {
    await request('sdk', {'text': text, 'kind': kind});
  }

  Future<void> renderer(String id, String kind) async {
    await request('renderer', {'id': id, 'kind': kind});
  }

  Future<void> close() async {
    for (final hold in _holds) {
      hold.deliver();
    }
    try {
      await request('close');
    } finally {
      for (final name in [voiceChannel, pcmChannel]) {
        messenger.setMockMethodCallHandler(MethodChannel(name), null);
      }
      await process.stdin.close();
      expect(await process.exitCode.timeout(deadline), 0, reason: errors.toString());
    }
  }
}

Future<void> waitFor(bool Function() check) async {
  final timer = Stopwatch()..start();
  while (!check()) {
    if (timer.elapsed >= deadline) throw StateError('Timed out waiting for a native call or event');
    await Future<void>.delayed(const Duration(milliseconds: 2));
  }
}

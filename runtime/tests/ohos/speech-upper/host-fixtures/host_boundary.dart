// Explicit app services not exercised by these host speech tests.
import 'dart:async';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter/services.dart';

final accountProvider = Provider<dynamic>((_) => throw UnimplementedError('account boundary'));
final activeConnectionProvider = Provider<dynamic>((_) => throw UnimplementedError('connection boundary'));
final settingsProvider = Provider<dynamic>((_) => throw UnimplementedError('settings boundary'));

class DiagnosticsChannel {
  const DiagnosticsChannel();
  final MethodChannel channel = const MethodChannel('dsh/diagnostics');
  Future<void> recordVoiceStage(String stage, {String? backend}) async {}
}

enum SpeechVoiceSource { deepseek, system, preset, openai, custom }
class SpeechVoiceSettings {
  const SpeechVoiceSettings({this.source = SpeechVoiceSource.deepseek, this.deepseekVoice = 'stella'});
  final SpeechVoiceSource source;
  final String deepseekVoice;
}
enum SpeechVoiceEventType { start, done, stopped, error, range, fallback }
class SpeechVoiceEvent {
  const SpeechVoiceEvent(this.type, this.id, {this.loudness});
  final SpeechVoiceEventType type;
  final String id;
  final List<double>? loudness;
}
class SpeechSpeaker {
  set settings(SpeechVoiceSettings next) {}
  String? lastError;
  Stream<SpeechVoiceEvent> get events => const Stream.empty();
  Stream<void> get stops => const Stream.empty();
  Future<bool> ready(SpeechVoiceSettings next) async => false;
  Future<bool> warmPhone() async => false;
  Future<String?> preview(SpeechVoiceSettings next, String text) async => throw UnimplementedError();
  void speak(String id, String text, {bool flush = false}) => throw UnimplementedError('not a speech playback test');
  void stop() {}
  void dispose() {}
}

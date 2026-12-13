import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:dsh_app/speech/speaker.dart';
import 'package:dsh_app/speech/voice_source.dart';
import 'package:dsh_app/ui/speech/speech_voice_page.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';
import 'package:dsh_app/l10n/gen/app_localizations.dart';
import 'package:dsh_app/speech/speech_settings.dart';
import 'package:dsh_app/state/android_features.dart' show operatingSystemProvider;
import 'package:dsh_app/ui/theme/app_theme.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

const _channel = MethodChannel('dsh/speech_output');

void main() {
  group('voice page', () {
    testWidgets('MiMo from the presets: a key and a voice are all it takes', (tester) async {
      // A phone-tall screen: the whole form fits, nothing hides under the bar.
      tester.view.physicalSize = const Size(1080, 3600);
      tester.view.devicePixelRatio = 2;
      addTearDown(tester.view.reset);
      SharedPreferences.setMockInitialValues({});
      final calls = <MethodCall>[];
      const secureChannel = MethodChannel('plugins.it_nomads.com/flutter_secure_storage');
      final secureValues = <String, String>{};
      final release = Completer<void>();
      var armed = false;
      var secureEntered = 0;
      var secureReturned = 0;
      var heldEntered = 0;
      var heldReturned = 0;
      var timerStarted = false;
      var timerAdvanced = false;
      final messenger = tester.binding.defaultBinaryMessenger;
      messenger.setMockMethodCallHandler(secureChannel, (call) async {
        final args = call.arguments as Map;
        final storageKey = args['key']! as String;
        if (call.method == 'read') return secureValues[storageKey];
        if (call.method != 'write') throw UnsupportedError(call.method);
        final value = args['value']! as String;
        secureEntered++;
        if (armed &&
            storageKey == 'speech_voice_preset_keys' &&
            (jsonDecode(value) as Map)['mimo'] == 'mimo-edited') {
          armed = false;
          heldEntered++;
          await release.future;
          heldReturned++;
        }
        secureValues[storageKey] = value;
        secureReturned++;
        return null;
      });
      tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(_channel, (call) async {
        calls.add(call);
        return switch (call.method) {
          'ready' || 'speak' || 'play' => true,
          _ => null,
        };
      });
      addTearDown(() => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(_channel, null));
      final folder = Directory.systemTemp.createTempSync('speech-output-preset');
      addTearDown(() {
        try {
          folder.deleteSync(recursive: true);
        } on FileSystemException {
          // The system clears temp.
        }
      });
      final sent = <http.Request>[];
      final wav = [...'RIFF'.codeUnits, 36, 0, 0, 0, ...'WAVE'.codeUnits];
      final client = MockClient((request) async {
        sent.add(request);
        return http.Response(
          jsonEncode({
            'choices': [
              {
                'message': {
                  'audio': {'data': base64.encode(wav)},
                },
              },
            ],
          }),
          200,
        );
      });
      addTearDown(() async {
        // Release pending secure writes before unmounting the page.
        armed = false;
        if (!release.isCompleted) release.complete();
        await tester.pump();
        if (timerStarted && !timerAdvanced) {
          await tester.pump(const Duration(milliseconds: 400));
        }
        await tester.pumpWidget(const SizedBox());
        await tester.pump();
        messenger.setMockMethodCallHandler(secureChannel, null);
      });
      await tester.pumpWidget(
        ProviderScope(
          overrides: [
            speechVoiceClientProvider.overrideWithValue(() => client),
            speechVoiceFolderProvider.overrideWithValue(() async => folder),
          ],
          child: MaterialApp(
            theme: buildDarkTheme(),
            localizationsDelegates: L10n.localizationsDelegates,
            supportedLocales: L10n.supportedLocales,
            locale: const Locale('zh'),
            home: const SpeechVoicePage(),
          ),
        ),
      );
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      await tester.pumpAndSettle();

      await tester.tap(find.text('常用服务'));
      await tester.pumpAndSettle();
      expect(find.text('小米 MiMo'), findsOneWidget);
      final key = find.byWidgetPredicate((w) => w is TextField && w.decoration?.hintText == 'sk-…');
      await tester.scrollUntilVisible(key, 200, scrollable: find.byType(Scrollable).first);
      await tester.enterText(key, 'mimo-key');
      await tester.scrollUntilVisible(find.text('茉莉 · 女声'), 200, scrollable: find.byType(Scrollable).first);
      await tester.tap(find.text('茉莉 · 女声'));
      await tester.pump(const Duration(milliseconds: 500));

      await tester.scrollUntilVisible(find.text('试听'), 300, scrollable: find.byType(Scrollable).first);
      await tester.pumpAndSettle();
      await tester.tap(find.text('试听'));
      for (var i = 0; i < 20 && !calls.any((c) => c.method == 'play'); i++) {
        await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 30)));
        await tester.pump();
      }
      final l10n = L10n.of(tester.element(find.byType(SpeechVoicePage)));
      expect(find.text(l10n.speechOutputPreviewOk), findsOneWidget);
      expect(sent.single.url.host, 'api.xiaomimimo.com');
      expect(sent.single.headers['api-key'], 'mimo-key');
      expect(((jsonDecode(sent.single.body) as Map)['audio'] as Map)['voice'], '茉莉');

      // The public notifier seeds A/B/C; only the following UI choices are
      // under the held write. No private Page field or replacement notifier.
      final container = ProviderScope.containerOf(tester.element(find.byType(SpeechVoicePage)));
      final notifier = container.read(speechVoiceSettingsProvider.notifier);
      const seedKeys = {'mimo': 'mimo-key', 'bailian': 'bailian-key', 'openai': 'openai-key'};
      const voices = {'mimo': '茉莉', 'bailian': 'Cherry', 'openai': 'coral'};
      final seed = notifier.update(
        container.read(speechVoiceSettingsProvider)!.copyWith(
          preset: 'mimo',
          presetKeys: seedKeys,
          presetVoices: voices,
        ),
      );
      await tester.pump();
      await seed;
      await tester.pump();
      final prefs = await SharedPreferences.getInstance();
      expect(container.read(speechVoiceSettingsProvider)!.preset, 'mimo');
      expect((jsonDecode(prefs.getString('speech_voice_v1')!) as Map)['preset'], 'mimo');
      expect(jsonDecode(secureValues['speech_voice_preset_keys']!), seedKeys);
      expect(secureReturned, secureEntered);

      // Arrange visibility before arming; no scroll/focus/rebuild after B
      // returns may repair the stale snapshot that the timer must expose.
      await tester.scrollUntilVisible(find.text('OpenAI'), -300, scrollable: find.byType(Scrollable).first);
      await tester.scrollUntilVisible(key, 200, scrollable: find.byType(Scrollable).first);
      await tester.pump();
      expect(find.text('阿里云百炼').hitTestable(), findsOneWidget);
      expect(find.text('OpenAI').hitTestable(), findsOneWidget);
      expect(key.hitTestable(), findsOneWidget);
      final beforeWrites = secureEntered;
      const editedKeys = {'mimo': 'mimo-edited', 'bailian': 'bailian-key', 'openai': 'openai-key'};
      armed = true;
      timerStarted = true;
      await tester.enterText(key, 'mimo-edited');
      await tester.tap(find.text('阿里云百炼'));
      await tester.pump();
      expect(heldEntered, 1);
      expect(heldReturned, 0);
      expect(secureEntered, beforeWrites + 1);
      expect(container.read(speechVoiceSettingsProvider)!.preset, 'bailian');
      expect((jsonDecode(prefs.getString('speech_voice_v1')!) as Map)['preset'], 'bailian');

      await tester.tap(find.text('OpenAI'));
      await tester.pump();
      expect(container.read(speechVoiceSettingsProvider)!.preset, 'openai');
      expect((jsonDecode(prefs.getString('speech_voice_v1')!) as Map)['preset'], 'openai');
      expect(tester.widget<TextField>(key).controller!.text, 'openai-key');
      final coral = find.byWidgetPredicate((w) => w is TextField && w.decoration?.hintText == 'coral');
      expect(tester.widget<TextField>(coral).controller!.text, 'coral');
      expect(heldReturned, 0);
      expect(secureEntered, beforeWrites + 1, reason: 'C keeps the already published key map');

      // C's frame has completed. Only the old B storage reply now resumes;
      // its completion schedules no Page build of its own.
      release.complete();
      await tester.pump();
      expect(heldReturned, 1);
      expect(secureReturned, secureEntered);
      expect(jsonDecode(secureValues['speech_voice_preset_keys']!), editedKeys);
      await tester.pump(const Duration(milliseconds: 400));
      timerAdvanced = true;
      await tester.pump();
      final saved = container.read(speechVoiceSettingsProvider)!;
      expect(saved.preset, 'openai');
      expect(saved.presetKeys, editedKeys);
      expect(saved.presetVoices, voices);
      expect(jsonDecode(prefs.getString('speech_voice_v1')!), saved.plain());
      expect(jsonDecode(secureValues['speech_voice_preset_keys']!), editedKeys);
      expect(secureEntered, beforeWrites + 1, reason: 'the timer has no stale service fields to save');
      expect(secureReturned, secureEntered);
      await tester.pumpWidget(const SizedBox());
    });
    testWidgets('an OpenAI-compatible voice: fill it in, hear it, or see why not', (tester) async {
      // Tall enough for the sources list and the form.
      tester.view.physicalSize = const Size(1080, 3600);
      tester.view.devicePixelRatio = 2;
      addTearDown(tester.view.reset);
      SharedPreferences.setMockInitialValues({});
      final calls = <MethodCall>[];
      tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(_channel, (call) async {
        calls.add(call);
        return switch (call.method) {
          'ready' || 'speak' || 'play' => true,
          _ => null,
        };
      });
      addTearDown(() => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(_channel, null));
      final folder = Directory.systemTemp.createTempSync('speech-output-page');
      addTearDown(() {
        try {
          folder.deleteSync(recursive: true);
        } on FileSystemException {
          // The system clears temp.
        }
      });
      var status = 200;
      final sent = <http.Request>[];
      final client = MockClient((request) async {
        sent.add(request);
        if (status != 200) return http.Response('{"error":"invalid key"}', status);
        // A minimal WAV header with no samples is enough to be audio.
        return http.Response.bytes([...'RIFF'.codeUnits, 36, 0, 0, 0, ...'WAVE'.codeUnits], 200);
      });
      await tester.pumpWidget(
        ProviderScope(
          overrides: [
            speechVoiceClientProvider.overrideWithValue(() => client),
            speechVoiceFolderProvider.overrideWithValue(() async => folder),
          ],
          child: MaterialApp(
            theme: buildDarkTheme(),
            localizationsDelegates: L10n.localizationsDelegates,
            supportedLocales: L10n.supportedLocales,
            locale: const Locale('zh'),
            home: const SpeechVoicePage(),
          ),
        ),
      );
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      await tester.pumpAndSettle();

      await tester.tap(find.text('OpenAI 兼容接口'));
      await tester.pumpAndSettle();
      Finder field(String hint) => find.byWidgetPredicate((w) => w is TextField && w.decoration?.hintText == hint);
      await tester.enterText(field('sk-…'), 'sk-voice');
      await tester.enterText(field('alloy'), 'nova');
      await tester.pump(const Duration(milliseconds: 500));

      // The page builds as it scrolls.
      await tester.scrollUntilVisible(find.text('试听'), 300, scrollable: find.byType(Scrollable).first);
      await tester.pumpAndSettle();
      await tester.tap(find.text('试听'));
      for (var i = 0; i < 20 && !calls.any((c) => c.method == 'play'); i++) {
        await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 30)));
        await tester.pump();
      }
      final l10n = L10n.of(tester.element(find.byType(SpeechVoicePage)));
      expect(find.text(l10n.speechOutputPreviewOk), findsOneWidget);
      expect(sent.single.headers['authorization'], 'Bearer sk-voice');
      expect((jsonDecode(sent.single.body) as Map)['voice'], 'nova');

      status = 401;
      await tester.tap(find.text('试听'));
      final error = l10n.speechOutputPreviewFailed('HTTP 401 {"error":"invalid key"}');
      for (var i = 0; i < 20 && find.text(error).evaluate().isEmpty; i++) {
        await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 30)));
        await tester.pump();
      }
      expect(find.text(error), findsOneWidget);
      await tester.pumpWidget(const SizedBox());
    });

    for (final (os, sources) in [
      ('ohos', ['deepseek', 'system']),
      ('android', ['deepseek', 'system', 'preset', 'openai', 'custom']),
    ]) {
      testWidgets('朗读 on $os offers the voices it can play: $sources', (tester) async {
        SharedPreferences.setMockInitialValues({});
        // The page saves on its way out, so the container outlives it.
        final container = ProviderContainer(overrides: [operatingSystemProvider.overrideWithValue(os)]);
        addTearDown(container.dispose);
        await tester.pumpWidget(
          UncontrolledProviderScope(
            container: container,
            child: MaterialApp(
              theme: buildDarkTheme(),
              localizationsDelegates: L10n.localizationsDelegates,
              supportedLocales: L10n.supportedLocales,
              locale: const Locale('zh'),
              home: const SpeechVoicePage(),
            ),
          ),
        );
        await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
        await tester.pumpAndSettle();
        expect([
          for (final source in SpeechVoiceSource.values)
            if (find.byKey(ValueKey('voice-source-${source.name}')).evaluate().isNotEmpty) source.name,
        ], sources);
        await tester.pumpWidget(const SizedBox());
        await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 50)));
      });
    }
  });
}

// Loopback HTTP authentication and the actual $events mux stream for lifecycle tests.
import 'dart:convert';
import 'dart:io';

import 'package:dsh_client/dsh_client.dart';

class _LoopbackHttp extends HttpOverrides {}

class SessionMuxHost {
  SessionMuxHost._(this._server) {
    _server.listen(_handle);
  }

  static Future<SessionMuxHost> start() async =>
      SessionMuxHost._(await HttpServer.bind(InternetAddress.loopbackIPv4, 0));

  final HttpServer _server;
  DshClient? _client;
  late void Function(Map<String, Object?>) event;
  int _generation = 0;

  // The widget binding's HTTP stub must not replace this client's loopback socket.
  Future<DshClient> connect() => HttpOverrides.runWithHttpOverrides(() async {
    final client = await DshClient.connect(
      baseUri: Uri.parse('http://127.0.0.1:${_server.port}'),
      token: 'test',
      muxOptions: const MuxOptions(autoReconnect: false),
    );
    _client = client;
    return client;
  }, _LoopbackHttp());

  Future<void> _handle(HttpRequest request) async {
    const cookie = 'dsh-auth-lifecycle=v1.test';
    if (request.uri.path == '/' && request.uri.queryParameters['token'] == 'test') {
      request.response
        ..statusCode = HttpStatus.seeOther
        ..headers.set('location', './')
        ..headers.add('set-cookie', '$cookie; Path=/; HttpOnly');
    } else if (request.headers.value('cookie') != cookie) {
      request.response.statusCode = HttpStatus.unauthorized;
    } else if (request.uri.path == '/api/remote.mux') {
      final socket = await WebSocketTransformer.upgrade(request);
      final generation = ++_generation;
      socket.listen((raw) {
        final frame = jsonDecode(raw as String) as Map;
        if (frame['type'] == 'open' && frame['endpoint'] == r'$events') {
          final stream = frame['streamId'] as String;
          event = (value) => socket.add(jsonEncode({'type': 'item', 'streamId': stream, 'value': value}));
          event({'type': 'ready', 'clientId': 'client-$generation', 'host': {'home': '/test'}});
        }
      });
      return;
    } else {
      request.response.statusCode = HttpStatus.notFound;
    }
    await request.response.close();
  }

  Future<void> status(DshClient client, {String session = 'task', bool running = false}) async {
    final delivered = client.mux.hostEventReceipts.firstWhere((r) => r.event is SessionStatusEvent);
    event({'type': 'emit', 'event': 'api-session/status', 'args': [session, running]});
    await delivered;
  }

  Future<void> close() async {
    try {
      await _client?.close();
    } finally {
      await _server.close(force: true);
    }
  }
}

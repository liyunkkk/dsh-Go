import 'dart:convert';
import 'dart:io';

import 'package:cryptography/cryptography.dart';
import 'package:cryptography/dart.dart';
import 'package:dsh_client/dsh_client.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:path_provider/path_provider.dart';

import '../remote/secret_store.dart';
import 'hosts_state.dart';
import 'read_list_data.dart';

typedef PreviewLine = ({bool user, String text});

/// A single drawer projection and one conversation's readable tail. Never
/// deserialize these into ChatItems: even plain text can contain active cards.
class LocalChatPreview {
  const LocalChatPreview._(this.at, this.rows, this.sessionId, this.lines);

  static const maxRows = 24;
  static const maxLines = 12;
  static const maxUnits = 8192;
  final DateTime at;
  final CachedSessions rows;
  final String? sessionId;
  final List<PreviewLine> lines;

  static bool eligible(SessionSummary row) =>
      !row.blank &&
      !row.isSubagent &&
      row.origin != 'side' &&
      row.origin != 'private' &&
      row.sessionId.isNotEmpty &&
      row.sessionId.length <= 256 &&
      row.raw['private'] != true &&
      row.projections.values['private'] != true;

  factory LocalChatPreview.capture({
    required DateTime at,
    required Iterable<SessionSummary> sessions,
    required String? workspaceVersion,
    required String? workspaceLabel,
    required String? selected,
    required List<ChatItem> items,
  }) {
    final recent = sessions.where(eligible).take(maxRows).toList();
    // Reading an older conversation shouldn't evict that very conversation.
    if (selected != null && recent.length == maxRows && !recent.any((row) => row.sessionId == selected)) {
      final open = sessions.where((row) => row.sessionId == selected && eligible(row)).firstOrNull;
      if (open != null) recent.last = open;
    }
    final rows = CachedSessions(
      sessions: [
        for (final row in recent)
          row.copyWith(projections: SessionProjections(-1, {'title': _excerpt(row.title ?? '', 192)})),
      ],
      bots: const [],
      workspaceVersion: workspaceVersion,
      scoped: workspaceVersion != null,
      workspaceLabel: workspaceLabel,
    );
    final lines = <PreviewLine>[];
    if (selected != null && recent.any((row) => row.sessionId == selected)) {
      var remaining = maxUnits;
      for (final item in items.reversed.take(128)) {
        final text = switch (item) {
          UserChatItem(sourceKind: 'user') when item.seq >= 0 => item.text,
          AssistantChatItem(streaming: false, interrupted: false, seq: final seq?) when seq >= 0 => item.text,
          _ => '',
        };
        if (text.isEmpty) continue;
        final excerpt = _excerpt(text, remaining);
        lines.add((user: item is UserChatItem, text: excerpt));
        remaining -= excerpt.length;
        if (remaining < 2 || lines.length == maxLines) break;
      }
    }
    return LocalChatPreview._(at, rows, lines.isEmpty ? null : selected, List.unmodifiable(lines.reversed));
  }

  static String _excerpt(String text, int limit) {
    if (text.length <= limit) return text;
    var end = limit - 1;
    if (end > 0 && (text.codeUnitAt(end - 1) & 0xfc00) == 0xd800) end--;
    return '${text.substring(0, end)}…';
  }

  Map<String, Object?> _encode() => {
    'at': at.millisecondsSinceEpoch,
    ...rows.toJson(),
    'selected': sessionId,
    'lines': [for (final line in lines) [line.user, line.text]],
  };

  static LocalChatPreview? _decode(Map<String, dynamic> json, DateTime now, Duration ttl) {
    final at = DateTime.fromMillisecondsSinceEpoch(json['at'] as int);
    if (at.isAfter(now) || !now.isBefore(at.add(ttl))) return null;
    final sessions = json['sessions'] as List;
    final lines = json['lines'] as List;
    if (sessions.length > maxRows || lines.length > maxLines) return null;
    final rows = CachedSessions(
      sessions: [
        for (final row in sessions.cast<Map<String, dynamic>>())
          SessionSummary(
            sessionId: row['id'] as String,
            updatedAt: DateTime.fromMillisecondsSinceEpoch(row['updated'] as int),
            running: false,
            blank: false,
            agentAvailable: false,
            projections: SessionProjections(-1, {'title': ReadListData.optional(row['title'] as String?, 192)}),
          ),
      ],
      bots: const [],
      workspaceVersion: json['workspaceVersion'] as String?,
      scoped: json['scoped'] as bool,
      workspaceLabel: json['workspaceLabel'] as String?,
    );
    final id = json['selected'] as String?;
    if (id != null && !rows.sessions.any((row) => row.sessionId == id)) return null;
    final tail = [for (final line in lines.cast<List>()) (user: line[0] as bool, text: line[1] as String)];
    if (tail.fold<int>(0, (sum, line) => sum + line.text.length) > maxUnits) return null;
    return LocalChatPreview._(at, rows, id, List.unmodifiable(tail));
  }
}

/// Like SessionBackupStore, but disposable: one file outside backup storage,
/// a separate Keystore key and authenticated binding to the local profile/view.
class LocalChatCache {
  LocalChatCache(this._secrets, {Future<Directory> Function()? root}) : _root = root ?? getApplicationCacheDirectory;

  static const _keyName = 'local_chat_preview.v1';
  static const maxBytes = 128 * 1024;
  final SecretStore _secrets;
  final Future<Directory> Function() _root;
  final _aes = DartAesGcm.with256bits();
  Future<void> _writing = Future.value();
  int _revision = 0;
  bool get cold => _revision == 0;

  Future<File> _file() async => File('${(await _root()).path}/local-chat-v1.enc');

  Future<LocalChatPreview?> read(String scope, DateTime now, Duration ttl) async {
    // Only cold reads. Once this process has a live projection or a deletion,
    // even an outstanding disk read has lost its display authority.
    if (_revision != 0) return null;
    try {
      final file = await _file();
      if (!await file.exists() || await file.length() > maxBytes) return null;
      final key = await _secrets.read(_keyName);
      if (key == null) return null;
      final bytes = await file.readAsBytes();
      if (bytes.length > maxBytes || _revision != 0) return null;
      final plain = await _aes.decrypt(
        SecretBox.fromConcatenation(bytes, nonceLength: 12, macLength: 16),
        secretKey: SecretKey(base64Decode(key)),
        aad: utf8.encode(scope),
      );
      if (_revision != 0) return null;
      return LocalChatPreview._decode(jsonDecode(utf8.decode(plain)) as Map<String, dynamic>, now, ttl);
    } on Object {
      return null;
    }
  }

  Future<void> save(String scope, LocalChatPreview preview) {
    final revision = ++_revision;
    return _writing = _writing.then((_) async {
      if (revision != _revision) return;
      try {
        final file = await _file();
        var key = await _secrets.read(_keyName);
        if (key == null) {
          key = base64Encode(await (await _aes.newSecretKey()).extractBytes());
          await _secrets.write(_keyName, key);
        }
        if (revision != _revision) return;
        final box = await _aes.encrypt(
          utf8.encode(jsonEncode(preview._encode())),
          secretKey: SecretKey(base64Decode(key)),
          aad: utf8.encode(scope),
        );
        final bytes = box.concatenation();
        if (bytes.length > maxBytes || revision != _revision) return;
        final part = File('${file.path}.part');
        await part.writeAsBytes(bytes, flush: true);
        if (revision == _revision) await part.rename(file.path);
      } on Object {
        // Missing secure storage or a full cache must not interrupt a chat.
      }
    });
  }

  Future<void> clear() {
    _revision++;
    return _writing = _writing.then((_) async {
      // Revoke the key even if removing the cached ciphertext fails.
      try {
        await _secrets.delete(_keyName);
      } on Object {
        // The keystore may be locked. Still attempt to remove both files.
      }
      try {
        final file = await _file();
        final part = File('${file.path}.part');
        if (await file.exists()) await file.delete();
        if (await part.exists()) await part.delete();
      } on Object {
        // Cache cleanup is independent of login, deletion and reset outcomes.
      }
    });
  }
}

final localChatCacheProvider = Provider<LocalChatCache>((ref) => LocalChatCache(ref.watch(secretStoreProvider)));

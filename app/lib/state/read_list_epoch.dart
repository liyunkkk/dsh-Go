import 'dart:async';
import 'dart:io';

import 'package:flutter_riverpod/flutter_riverpod.dart';

import 'local_chat_cache.dart';

/// An in-process invalidation token, never a hash or copy of a credential.
/// Advancing before a credential write also covers a failed/partial write.
class ReadListCredentialEpoch extends Notifier<int> {
  @override
  int build() => 0;

  void advance() {
    state++;
    // This fence also precedes runtime reset and login/logout. Revoke the
    // disk snapshot even if the chat route hasn't mounted this launch.
    if (Platform.isAndroid || ref.exists(localChatCacheProvider)) {
      unawaited(ref.read(localChatCacheProvider).clear());
    }
  }
}

final readListCredentialEpochProvider = NotifierProvider<ReadListCredentialEpoch, int>(ReadListCredentialEpoch.new);

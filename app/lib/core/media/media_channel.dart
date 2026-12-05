import 'package:flutter/services.dart';

/// Flutter ↔ Kotlin 的通道名。两边必须一致，所以只在这里出现一次。
///
/// Kotlin 侧见 `MediaBridge.CHANNEL_NAME`。
const String kMediaChannelName = 'cn.shuiyin.watermark/media';

typedef MediaCallbackHandler = Future<dynamic> Function(MethodCall call);

/// 共享通道的反向回调分发器（Kotlin → Flutter）。
///
/// 视频进度（`onVideoProgress`）与模型下载进度（`onModelDownloadProgress`）共用
/// [kMediaChannelName]，不能各自直接 `setMethodCallHandler` 互相覆盖。
class MediaChannelDispatcher {
  MediaChannelDispatcher._();

  static const MethodChannel _defaultChannel = MethodChannel(kMediaChannelName);
  static final Map<String, Set<MediaCallbackHandler>> _listeners =
      <String, Set<MediaCallbackHandler>>{};
  static bool _attached = false;

  static void addListener(String method, MediaCallbackHandler handler) {
    final set = _listeners.putIfAbsent(method, () => <MediaCallbackHandler>{});
    set.add(handler);
    if (!_attached) {
      _attached = true;
      _defaultChannel.setMethodCallHandler(_dispatch);
    }
  }

  static void removeListener(String method, MediaCallbackHandler handler) {
    final set = _listeners[method];
    if (set == null) return;
    set.remove(handler);
    if (set.isEmpty) _listeners.remove(method);
    if (_listeners.isEmpty && _attached) {
      _attached = false;
      _defaultChannel.setMethodCallHandler(null);
    }
  }

  static Future<dynamic> _dispatch(MethodCall call) async {
    final set = _listeners[call.method];
    if (set == null || set.isEmpty) return null;
    for (final listener in List<MediaCallbackHandler>.of(set)) {
      await listener(call);
    }
    return null;
  }
}

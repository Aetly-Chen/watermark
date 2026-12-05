import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../processing/processing_error.dart';
import 'media_channel.dart';

/// 端侧扩展 AI 模型（如 LaMa）的本地安装状态快照。
@immutable
class AiModelStatus {
  const AiModelStatus({
    required this.modelId,
    required this.installed,
    this.sizeBytes = 0,
    this.estimatedBytes = 208000000,
    this.path,
  });

  factory AiModelStatus.fromChannelMap(Map<String, Object?> map) {
    return AiModelStatus(
      modelId: map['modelId'] as String? ?? AiModelManager.lamaModelId,
      installed: map['installed'] as bool? ?? false,
      sizeBytes: (map['sizeBytes'] as num?)?.toInt() ?? 0,
      estimatedBytes: (map['estimatedBytes'] as num?)?.toInt() ?? 208000000,
      path: map['path'] as String?,
    );
  }

  final String modelId;
  final bool installed;
  final int sizeBytes;
  final int estimatedBytes;
  final String? path;
}

typedef ModelDownloadProgress = void Function(int downloadedBytes, int totalBytes);

/// 扩展 AI 模型按需下载客户端（走统一原生媒体通道）。
class AiModelManager {
  const AiModelManager({MethodChannel? channel})
    : _channel = channel ?? const MethodChannel(kMediaChannelName);

  static const String lamaModelId = 'lama';

  final MethodChannel _channel;

  Future<AiModelStatus> getStatus({String modelId = lamaModelId}) async {
    try {
      final raw = await _channel.invokeMapMethod<String, Object?>(
        'getModelStatus',
        <String, Object?>{'modelId': modelId},
      );
      if (raw == null) {
        return AiModelStatus(modelId: modelId, installed: false);
      }
      return AiModelStatus.fromChannelMap(raw);
    } on MissingPluginException {
      return AiModelStatus(modelId: modelId, installed: false);
    } on PlatformException catch (error) {
      throw ProcessingException(
        ProcessingErrorCode.fromCode(error.code),
        detail: error.message,
      );
    }
  }

  Future<AiModelStatus> download({
    String modelId = lamaModelId,
    String? customUrl,
    ModelDownloadProgress? onProgress,
  }) async {
    final listenProgress = onProgress != null;
    final useSharedDispatcher = _channel.name == kMediaChannelName;
    Future<dynamic> handleProgress(MethodCall call) async {
      if (call.method != 'onModelDownloadProgress') return null;
      final args = call.arguments;
      if (args is! Map || args['modelId'] != modelId) return null;
      onProgress!(
        (args['downloadedBytes'] as num?)?.toInt() ?? 0,
        (args['totalBytes'] as num?)?.toInt() ?? 0,
      );
      return null;
    }

    if (listenProgress) {
      if (useSharedDispatcher) {
        MediaChannelDispatcher.addListener(
          'onModelDownloadProgress',
          handleProgress,
        );
      } else {
        _channel.setMethodCallHandler(handleProgress);
      }
    }

    try {
      final raw = await _channel.invokeMapMethod<String, Object?>(
        'downloadModel',
        <String, Object?>{
          'modelId': modelId,
          'url': ?customUrl,
        },
      );
      if (raw == null) {
        throw const ProcessingException(
          ProcessingErrorCode.nativeFailure,
          detail: '模型下载未返回状态信息',
        );
      }
      return AiModelStatus.fromChannelMap(raw);
    } on PlatformException catch (error) {
      throw ProcessingException(
        ProcessingErrorCode.fromCode(error.code),
        detail: error.message,
      );
    } on MissingPluginException {
      throw const ProcessingException(
        ProcessingErrorCode.nativeFailure,
        detail: '当前运行环境不支持原生模型下载',
      );
    } finally {
      if (listenProgress) {
        if (useSharedDispatcher) {
          MediaChannelDispatcher.removeListener(
            'onModelDownloadProgress',
            handleProgress,
          );
        } else {
          _channel.setMethodCallHandler(null);
        }
      }
    }
  }

  Future<void> cancelDownload({String modelId = lamaModelId}) async {
    try {
      await _channel.invokeMethod<void>(
        'cancelModelDownload',
        <String, Object?>{'modelId': modelId},
      );
    } on MissingPluginException {
      // 测试或非 Android 平台忽略
    }
  }

  Future<AiModelStatus> delete({String modelId = lamaModelId}) async {
    try {
      final raw = await _channel.invokeMapMethod<String, Object?>(
        'deleteModel',
        <String, Object?>{'modelId': modelId},
      );
      if (raw == null) {
        return AiModelStatus(modelId: modelId, installed: false);
      }
      return AiModelStatus.fromChannelMap(raw);
    } on MissingPluginException {
      return AiModelStatus(modelId: modelId, installed: false);
    } on PlatformException catch (error) {
      throw ProcessingException(
        ProcessingErrorCode.fromCode(error.code),
        detail: error.message,
      );
    }
  }
}

final Provider<AiModelManager> aiModelManagerProvider = Provider<AiModelManager>(
  (ref) => const AiModelManager(),
);

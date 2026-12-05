import 'package:flutter/foundation.dart';

import 'mask_plan.dart';

enum MediaKind { image, video }

/// 处理引擎。MVP 只有 [localBasic]，另外两个是接口层的预留，
/// 让 UI 将来可以在不改变调用方的前提下切换实现。
enum ProcessingMode { localBasic, localAi, cloudAi }

enum OutputQuality {
  standard('标准'),
  high('高清');

  const OutputQuality(this.label);

  final String label;
}

/// 图片去水印引擎模式。
enum ImageRepairMethod {
  auto('快速 AI', 'auto', '内置 MI-GAN，速度快，适合常见水印'),
  lama('精细 LaMa', 'lama', '按需下载高精度模型，复杂主体轮廓与直线更自然'),
  translucent('半透明/浮雕', 'translucent', '不挖洞双极性剥离半透明及 3D 浮雕水印，保住红白等高对比折角');

  const ImageRepairMethod(this.label, this.channelValue, this.description);

  final String label;
  final String channelValue;
  final String description;
}

/// 一次处理请求。
///
/// 注意 `plan` 是 [MaskPlan] 而不是单个 maskPath —— 见 mask_plan.dart 的注释。
@immutable
class ProcessingRequest {
  const ProcessingRequest({
    required this.taskId,
    required this.inputPath,
    required this.outputPath,
    required this.mediaKind,
    required this.plan,
    this.mode = ProcessingMode.localBasic,
    this.outputQuality = OutputQuality.standard,
    this.refineMask = false,
    this.radius,
    this.exifSourcePath,
    this.method = 'auto',
    this.protectMaskPath,
    this.fineMask = false,
  });

  final String taskId;

  /// 已按显示方向「压平」的输入文件（EXIF 旋转在 Dart 侧已消解，见 mask_composer）
  final String inputPath;

  final String outputPath;
  final MediaKind mediaKind;
  final ProcessingMode mode;
  final MaskPlan plan;
  final OutputQuality outputQuality;

  /// 修复半径（像素）的**显式覆盖**。null = 按质量档位推导。
  final int? radius;

  /// Telea 的邻域半径 / AI 路径的外扩强度参考。
  int get inpaintRadius =>
      radius ?? (outputQuality == OutputQuality.high ? 8 : 6);

  /// 是否在框内细分 Mask（**默认关**）。
  final bool refineMask;

  /// 原始 JPEG 文件路径（非空时，原生侧输出 JPEG 并复制拍摄时间、GPS 等 EXIF 元数据）。
  final String? exifSourcePath;

  /// 原生修复引擎路由标识：`auto`（MI-GAN）/ `lama` / `translucent` / `telea`。
  final String method;

  /// 主体保护遮罩 PNG 路径（白色=绝对不可改动的主体像素）。
  final String? protectMaskPath;

  /// true 表示纯精细笔刷涂抹（无粗矩形框），原生侧自动收紧膨胀半径。
  final bool fineMask;

  Map<String, Object?> toChannelMap() => <String, Object?>{
    'taskId': taskId,
    'inputPath': inputPath,
    'maskPath': plan.staticMaskPath,
    'outputPath': outputPath,
    'radius': inpaintRadius,
    'method': method,
    'refine': refineMask,
    'fineMask': fineMask,
    if (protectMaskPath != null) 'protectMaskPath': protectMaskPath,
    if (exifSourcePath != null) 'exifSourcePath': exifSourcePath,
  };
}

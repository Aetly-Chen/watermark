import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../core/format/sizes.dart';
import '../../../core/processing/processing_request.dart';
import '../../../core/theme/app_tokens.dart';
import '../../../core/widgets/app_button.dart';
import '../../../core/widgets/app_card.dart';
import '../../../core/widgets/before_after_view.dart';
import '../../../core/widgets/editor_canvas_layout.dart';
import '../../../core/widgets/mask_tool_chip.dart';
import '../application/image_edit_controller.dart';
import '../domain/mask_area.dart';
import '../domain/mask_draft.dart';
import 'widgets/selection_canvas.dart';

/// 02 图片去水印 / 03 图片修复结果（同一路由，按是否有结果切换展示）。
class ImageEditorPage extends ConsumerWidget {
  const ImageEditorPage({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final t = AppTokens.of(context);
    final textTheme = Theme.of(context).textTheme;
    final state = ref.watch(imageEditControllerProvider);
    final controller = ref.read(imageEditControllerProvider.notifier);

    return Scaffold(
      appBar: AppBar(
        title: const Text('图片去水印'),
        actions: [
          if (state.hasImage)
            TextButton(
              onPressed: state.busy ? null : controller.reset,
              style: TextButton.styleFrom(foregroundColor: t.flameTxt),
              child: const Text('重置选区'),
            ),
          const SizedBox(width: 8),
        ],
      ),
      body: EditorCanvasLayout(
        // ── 画布 ──
        canvas: Container(
          margin: const EdgeInsets.fromLTRB(16, 4, 16, 0),
          clipBehavior: Clip.antiAlias,
          decoration: BoxDecoration(
            color: t.media,
            borderRadius: BorderRadius.circular(AppTokens.radiusCard),
          ),
          child: _CanvasArea(state: state, controller: controller),
        ),

        // ── 下方面板 ──
        controls: !state.hasImage
            ? const SizedBox.shrink()
            : Padding(
                padding: EdgeInsets.fromLTRB(
                  16,
                  10,
                  16,
                  state.hasResult ? 10 : 8,
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    // 用 Wrap 而不是 Row + Spacer：320dp 的小屏上这条会横向溢出
                    // （实测溢出 29px，真机上是黄黑条纹）。Spacer 要求两边都放得下，
                    // 窄屏放不下就只能报溢出 —— 折行比裁掉字好。
                    Wrap(
                      spacing: 16,
                      runSpacing: 4,
                      crossAxisAlignment: WrapCrossAlignment.center,
                      children: [
                        _Meta(
                          label: '原图',
                          value: state.imageSize == null
                              ? '—'
                              : '${state.imageSize!.width.toInt()} × ${state.imageSize!.height.toInt()}',
                        ),
                        _Meta(label: '遮罩', value: maskLabel(state)),
                        if (state.editRound > 1)
                          _Meta(label: '轮次', value: '第 ${state.editRound} 轮'),
                        if (state.elapsed != null)
                          Text(
                            '耗时 ${state.elapsed!.inMilliseconds} ms',
                            style: TextStyle(fontSize: 11.5, color: t.ink3),
                          ),
                      ],
                    ),
                    // 结果态画布最大化：隐藏工具栏、滑块与选区预警，点「重新定位选区」可退回编辑态。
                    if (!state.hasResult) ...[
                      if (_maskTooBig(state)) ...[
                        const SizedBox(height: 8),
                        _ErrorBanner(
                          message:
                              '选区占画面 ${_maskPercent(state)}%，贴着水印涂效果更自然',
                          hint: true,
                        ),
                      ],
                      const SizedBox(height: 8),
                      // 三个工具都是**真的能切**。之前只有一个「矩形选区」，
                      // 而且它是个假按钮（onTap 给的空函数）—— 原型上明明是四个工具。
                      // 同理：4 个 chip 在 320dp 上放不下（溢出 26px），折行
                      Wrap(
                        spacing: 8,
                        runSpacing: 8,
                        children: [
                          MaskToolChip(
                            icon: Icons.crop_free_rounded,
                            label: '矩形',
                            selected: state.tool == MaskTool.rect,
                            onTap: state.busy
                                ? null
                                : () => controller.setTool(MaskTool.rect),
                          ),
                          MaskToolChip(
                            icon: Icons.brush_outlined,
                            label: '涂抹',
                            selected: state.tool == MaskTool.brush,
                            onTap: state.busy
                                ? null
                                : () => controller.setTool(MaskTool.brush),
                          ),
                          MaskToolChip(
                            icon: Icons.shield_outlined,
                            label: '保护',
                            selected: state.tool == MaskTool.protect,
                            onTap: state.busy
                                ? null
                                : () => controller.setTool(MaskTool.protect),
                          ),
                          MaskToolChip(
                            icon: Icons.auto_fix_normal_outlined,
                            label: '橡皮',
                            selected: state.tool == MaskTool.eraser,
                            onTap: state.busy
                                ? null
                                : () => controller.setTool(MaskTool.eraser),
                          ),
                          // 撤销放在「清除」左边：用户想回去时第一个看到的是「退一步」，
                          // 而不是「全清」—— 全清是不可撤销的粗动作，不该是最顺手的那个。
                          MaskToolChip(
                            icon: Icons.undo_rounded,
                            label: '撤销',
                            selected: false,
                            onTap: state.busy || !state.canUndo
                                ? null
                                : controller.undo,
                          ),
                          MaskToolChip(
                            icon: Icons.backspace_outlined,
                            label: '清除',
                            selected: false,
                            onTap: state.busy || !state.draft.hasAnyAnnotation
                                ? null
                                : controller.clearDraft,
                          ),
                        ],
                      ),
                      const SizedBox(height: 8),
                      // 修复引擎模式切换：快速 AI / 精细 LaMa（按需下载）/ 半透明水印
                      Wrap(
                        spacing: 8,
                        runSpacing: 8,
                        children: [
                          for (final method in ImageRepairMethod.values)
                            MaskToolChip(
                              icon: switch (method) {
                                ImageRepairMethod.auto => Icons.bolt_rounded,
                                ImageRepairMethod.lama =>
                                  Icons.auto_awesome_outlined,
                                ImageRepairMethod.translucent =>
                                  Icons.layers_clear_outlined,
                              },
                              label: method.label,
                              selected: state.repairMethod == method,
                              onTap: state.busy || state.lamaDownloading
                                  ? null
                                  : () => controller.setRepairMethod(method),
                            ),
                        ],
                      ),
                      if (state.repairMethod == ImageRepairMethod.lama) ...[
                        const SizedBox(height: 8),
                        _LamaModelCard(state: state, controller: controller),
                      ],
                      // 画笔大小只在涂抹/保护/橡皮下出现：最小支持 4，配合双指放大像素级描边
                      if (state.tool != MaskTool.rect) ...[
                        const SizedBox(height: 4),
                        _SliderRow(
                          label: '笔宽',
                          valueLabel: '${state.brushSize.round()}',
                          value: state.brushSize,
                          min: 4,
                          max: 60,
                          divisions: 28,
                          onChanged: state.busy ? null : controller.setBrushSize,
                        ),
                      ],
                      // 修复强度：这个参数在引擎里一直都有（Telea 的邻域半径），
                      // 但界面上从来没有入口 —— 原型上却有，而且用户确实需要它：
                      // 水印压在细纹理上时要小一点，压在纯色背景上大一点更干净。
                      const SizedBox(height: 2),
                      _SliderRow(
                        label: '修复强度',
                        valueLabel: '${state.radius} px',
                        value: state.radius.toDouble(),
                        min: 2,
                        max: 16,
                        divisions: 14,
                        onChanged: state.busy ? null : controller.setRadius,
                      ),
                    ],
                    if (state.error != null) ...[
                      const SizedBox(height: 8),
                      _ErrorBanner(message: state.error!),
                    ],
                  ],
                ),
              ),

        // 主操作固定在底部：横屏 / 分屏下控制面板会变成可滚动，
        // 按钮跟着滚走的话，转屏后第一眼找不到操作入口。
        pinned: Padding(
          padding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            mainAxisSize: MainAxisSize.min,
            children: [
              if (state.hasResult) ...[
                if (state.saveError != null) ...[
                  _ErrorBanner(message: state.saveError!),
                  const SizedBox(height: 8),
                ],
                Row(
                  children: [
                    Expanded(
                      child: AppButton(
                        label: '重新定位选区',
                        variant: AppButtonVariant.secondary,
                        onPressed: state.saving
                            ? null
                            : controller.backToSelection,
                      ),
                    ),
                    const SizedBox(width: 10),
                    Expanded(
                      child: AppButton(
                        label: '继续精修',
                        variant: AppButtonVariant.secondary,
                        onPressed: state.saving
                            ? null
                            : controller.continueFromResult,
                      ),
                    ),
                  ],
                ),
                const SizedBox(height: 8),
                AppButton(
                  label: state.savedUri != null
                      ? '已存入相册'
                      : state.saving
                      ? '保存中…'
                      : '保存到相册',
                  icon: state.savedUri == null
                      ? Icons.download_rounded
                      : Icons.check_rounded,
                  onPressed: state.canSave ? controller.saveToGallery : null,
                ),
                if (state.savedUri != null) ...[
                  const SizedBox(height: 6),
                  Text(
                    '已存至 Pictures / 水印工坊',
                    textAlign: TextAlign.center,
                    style: textTheme.bodySmall,
                  ),
                ],
              ] else if (state.hasImage)
                AppButton(
                  label: state.busy ? '修复中…' : '开始修复',
                  icon: state.busy ? null : Icons.auto_fix_high_rounded,
                  onPressed: state.canRun ? controller.run : null,
                )
              else
                Row(
                  children: [
                    Expanded(
                      child: AppButton(
                        label: '从相册选择',
                        variant: AppButtonVariant.secondary,
                        icon: Icons.photo_library_outlined,
                        onPressed: controller.pickFromGallery,
                      ),
                    ),
                    const SizedBox(width: 10),
                    Expanded(
                      child: AppButton(
                        label: '用示例图',
                        onPressed: controller.loadSample,
                      ),
                    ),
                  ],
                ),
            ],
          ),
        ),
      ),
    );
  }
}

class _CanvasArea extends StatelessWidget {
  const _CanvasArea({required this.state, required this.controller});

  final ImageEditState state;
  final ImageEditController controller;

  @override
  Widget build(BuildContext context) {
    if (!state.hasImage) {
      return Center(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(
              Icons.image_outlined,
              size: 40,
              color: Colors.white.withValues(alpha: 0.45),
            ),
            const SizedBox(height: 10),
            Text(
              '还没有选图',
              style: TextStyle(
                fontSize: 13,
                color: Colors.white.withValues(alpha: 0.65),
              ),
            ),
          ],
        ),
      );
    }

    if (state.resultPath != null) {
      // 两张图同尺寸（修复不改分辨率，是必做校验的副产品），同一个 BoxFit 下
      // 位置完全重合，对比时不会错位。
      return BeforeAfterSwitch(
        // 同视频页：State 里记着上次停在哪一态，换结果就要换 key，
        // 否则「修复后」会从上一条记录带过来。
        key: ValueKey('compare-${state.resultPath}'),
        title: '图片对比',
        before: Image.memory(
          state.initialSource ?? state.source!,
          fit: BoxFit.contain,
          gaplessPlayback: true,
        ),
        after: Image.file(
          File(state.resultPath!),
          fit: BoxFit.contain,
          gaplessPlayback: true,
        ),
        imageAspect: state.imageSize == null || state.imageSize!.height == 0
            ? null
            : state.imageSize!.width / state.imageSize!.height,
      );
    }

    return SelectionCanvas(
      bytes: state.source!,
      imageSize: state.imageSize!,
      draft: state.draft,
      tool: state.tool,
      brushSize: state.brushSize,
      onDraftChanged: controller.setDraft,
      onGestureStart: controller.beginGesture,
      onGestureEnd: controller.endGesture,
    );
  }
}

double _ratioOf(ImageEditState state) {
  final size = state.imageSize;
  if (size == null || state.source == null || !state.draft.hasMask) return 0;
  if (size.width <= 0 || size.height <= 0) return 0;
  return maskCoverage(state.draft, aspect: size.width / size.height, gridWidth: 120);
}

/// 与视频页 `kBigMaskRatio` 同一阈值：TELEA 是扩散算法，洞一大只能填出平滑色块。
bool _maskTooBig(ImageEditState state) =>
    !state.busy && !state.saving && _ratioOf(state) > 0.12;

String _maskPercent(ImageEditState state) =>
    (_ratioOf(state) * 100).toStringAsFixed(0);

class _Meta extends StatelessWidget {
  const _Meta({required this.label, required this.value});

  final String label;
  final String value;

  @override
  Widget build(BuildContext context) {
    final t = AppTokens.of(context);
    return Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        Text(label, style: TextStyle(fontSize: 11.5, color: t.ink3)),
        const SizedBox(width: 5),
        Text(
          value,
          style: TextStyle(
            fontSize: 12.5,
            fontWeight: FontWeight.w600,
            color: t.ink,
          ),
        ),
      ],
    );
  }
}


class _ErrorBanner extends StatelessWidget {
  const _ErrorBanner({required this.message, this.hint = false});

  final String message;

  /// true = 提示而不是报错。同一块板子，换掉图标与配色 ——
  /// 「选区偏大」不是失败，用红色感叹号会让人以为出了问题。
  final bool hint;

  @override
  Widget build(BuildContext context) {
    final t = AppTokens.of(context);
    return AppCard(
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
      color: hint ? t.paper : t.flameSoft,
      borderColor: hint ? t.line : t.flameSoft,
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Icon(
            hint ? Icons.info_outline_rounded : Icons.error_outline_rounded,
            size: 16,
            color: hint ? t.ink3 : t.danger,
          ),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              message,
              style: TextStyle(
                fontSize: 12.5,
                color: hint ? t.ink2 : t.flameTxt,
              ),
            ),
          ),
        ],
      ),
    );
  }
}

/// 「遮罩」那一格的文案。
///
/// 抽成顶层函数而不是塞在 build 里：这里的换算（归一化 → 原图像素）是**容易错**的一段，
/// 错了会显示成「框了 300 × 448」但实际修的是别处。函数式写法能直接单测，
/// 不必为了断言一句话去渲染整个页面。
String maskLabel(ImageEditState state) {
  final draft = state.draft;
  final size = state.imageSize;
  final rect = draft.rect;
  final brushCount = draft.strokes.where((s) => !s.erase).length;
  final protectCount = draft.protectStrokes.where((s) => !s.erase).length;

  final parts = <String>[];
  if (rect != null && rect.width > 0 && rect.height > 0) {
    if (size == null) {
      parts.add('框选');
    } else {
      parts.add(
        '${(rect.width * size.width).round()} × '
        '${(rect.height * size.height).round()}',
      );
    }
  }
  if (brushCount > 0) parts.add('涂抹 $brushCount 笔');
  if (protectCount > 0) parts.add('保护 $protectCount 笔');
  if (parts.isEmpty) return '未标注';
  return parts.join(' · ');
}

/// 精细模式（LaMa）按需下载与本地状态管理卡片。
class _LamaModelCard extends StatelessWidget {
  const _LamaModelCard({required this.state, required this.controller});

  final ImageEditState state;
  final ImageEditController controller;

  @override
  Widget build(BuildContext context) {
    final t = AppTokens.of(context);
    final progress = state.lamaDownloadProgress;

    return AppCard(
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
      color: t.paper,
      borderColor: t.line,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Wrap(
            spacing: 8,
            runSpacing: 6,
            alignment: WrapAlignment.spaceBetween,
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Icon(
                    state.lamaInstalled
                        ? Icons.check_circle_outline_rounded
                        : Icons.cloud_download_outlined,
                    size: 16,
                    color: state.lamaInstalled ? t.flameTxt : t.ink3,
                  ),
                  const SizedBox(width: 6),
                  Flexible(
                    child: Text(
                      state.lamaInstalled
                          ? '精细模型已就绪（${formatBytes(state.lamaSizeBytes)}）'
                          : state.lamaDownloading
                          ? '正在下载精细模型…'
                          : '需按需下载精细模型（约 ${formatBytes(state.lamaEstimatedBytes)}）',
                      style: TextStyle(fontSize: 12, color: t.ink2),
                    ),
                  ),
                ],
              ),
              if (state.lamaDownloading)
                TextButton(
                  onPressed: controller.cancelLamaDownload,
                  style: TextButton.styleFrom(
                    foregroundColor: t.flameTxt,
                    padding: const EdgeInsets.symmetric(horizontal: 8),
                    minimumSize: const Size(0, 28),
                    tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                  ),
                  child: const Text('取消'),
                )
              else if (state.lamaInstalled)
                TextButton(
                  onPressed: state.busy ? null : controller.deleteLamaModel,
                  style: TextButton.styleFrom(
                    foregroundColor: t.ink3,
                    padding: const EdgeInsets.symmetric(horizontal: 8),
                    minimumSize: const Size(0, 28),
                    tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                  ),
                  child: const Text('删除释放空间'),
                )
              else
                TextButton(
                  onPressed: state.busy ? null : controller.downloadLamaModel,
                  style: TextButton.styleFrom(
                    foregroundColor: t.flameTxt,
                    padding: const EdgeInsets.symmetric(horizontal: 8),
                    minimumSize: const Size(0, 28),
                    tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                  ),
                  child: const Text('下载精细模型'),
                ),
            ],
          ),
          if (state.lamaDownloading) ...[
            const SizedBox(height: 6),
            ClipRRect(
              borderRadius: BorderRadius.circular(999),
              child: LinearProgressIndicator(
                value: progress,
                minHeight: 4,
                backgroundColor: t.line,
                color: t.flame,
              ),
            ),
            const SizedBox(height: 4),
            Text(
              progress == null
                  ? '已下载 ${formatBytes(state.lamaDownloadedBytes)}'
                  : '${(progress * 100).toStringAsFixed(0)}% · '
                      '${formatBytes(state.lamaDownloadedBytes)} / '
                      '${formatBytes(state.lamaTotalBytes)}',
              style: TextStyle(fontSize: 11, color: t.ink3),
            ),
          ],
          if (state.lamaError != null) ...[
            const SizedBox(height: 6),
            Text(
              state.lamaError!,
              style: TextStyle(fontSize: 11.5, color: t.danger),
            ),
          ],
        ],
      ),
    );
  }
}

/// 一行「标签 + 滑块 + 当前值」。
///
/// 抽出来是因为笔宽和修复强度是同一个形状 —— 两份手写 Row 迟早走样
/// （一个宽度 24、一个 30，一个不带 label）。
class _SliderRow extends StatelessWidget {
  const _SliderRow({
    required this.label,
    required this.valueLabel,
    required this.value,
    required this.min,
    required this.max,
    required this.divisions,
    required this.onChanged,
  });

  final String label;
  final String valueLabel;
  final double value;
  final double min;
  final double max;
  final int divisions;
  final ValueChanged<double>? onChanged;

  @override
  Widget build(BuildContext context) {
    final t = AppTokens.of(context);
    final theme = Theme.of(context);
    return Theme(
      data: theme.copyWith(
        materialTapTargetSize: MaterialTapTargetSize.shrinkWrap,
      ),
      child: SliderTheme(
        data: SliderTheme.of(context).copyWith(
          trackHeight: 3,
          thumbShape: const RoundSliderThumbShape(enabledThumbRadius: 7),
          overlayShape: const RoundSliderOverlayShape(overlayRadius: 14),
        ),
        child: Row(
          children: [
            SizedBox(
              width: 52,
              child: Text(label, style: TextStyle(fontSize: 12, color: t.ink3)),
            ),
            Expanded(
              child: Slider(
                value: value.clamp(min, max),
                min: min,
                max: max,
                divisions: divisions,
                label: valueLabel,
                onChanged: onChanged,
              ),
            ),
            SizedBox(
              width: 40,
              child: Text(
                valueLabel,
                textAlign: TextAlign.end,
                style: TextStyle(fontSize: 12, color: t.ink3),
              ),
            ),
          ],
        ),
      ),
    );
  }
}

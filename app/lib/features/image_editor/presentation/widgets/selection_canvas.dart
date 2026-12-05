import 'dart:math' as math;
import 'dart:typed_data';
import 'dart:ui' show PointMode;

import 'package:flutter/material.dart';

import '../../../../core/theme/app_tokens.dart';
import '../../domain/mask_draft.dart';

/// 图片画布 + 遮罩草稿（矩形 / 涂抹 / 保护 / 橡皮）+ 双指缩放平移。
///
/// 坐标系有三层，别混：
/// 1. **视口坐标**：`RenderBox` 的 local 坐标（手势拿到的就是这个）；
/// 2. **画布坐标**：扣掉双指缩放与平移变换后，图片按 `BoxFit.contain` 摆在画布里的实际位置；
/// 3. **归一化坐标 0..1**：只把这一层交给外面，`MaskComposer` 再乘回原图像素 ——
///    这样换设备、换屏幕尺寸、换缩略图策略都不会让遮罩错位。
///
/// 笔迹的**宽度换算也只在这里做**：状态里存的是「手指多粗」（逻辑像素，4..80），
/// 归一化 = 逻辑像素 / (渲染宽度 * 当前缩放倍率)。放大到 3 倍涂抹时笔刷自动变细 3 倍，
/// 便于贴着主体轮廓像素级精描。
class SelectionCanvas extends StatefulWidget {
  const SelectionCanvas({
    required this.bytes,
    required this.imageSize,
    required this.draft,
    required this.tool,
    required this.brushSize,
    required this.onDraftChanged,
    this.onGestureStart,
    this.onGestureEnd,
    super.key,
  });

  final Uint8List bytes;
  final Size imageSize;
  final MaskDraft draft;
  final MaskTool tool;

  /// 画笔直径（逻辑像素）
  final double brushSize;

  final ValueChanged<MaskDraft> onDraftChanged;

  /// 一次绘制/框选手势的起止（双指缩放平移不计入撤销栈）。
  final VoidCallback? onGestureStart;
  final VoidCallback? onGestureEnd;

  @override
  State<SelectionCanvas> createState() => _SelectionCanvasState();
}

class _SelectionCanvasState extends State<SelectionCanvas> {
  static const double _minScale = 1.0;
  static const double _maxScale = 5.0;

  /// 主体保护画笔预览色（与火焰橙形成清晰区分）
  static const Color _protectColor = Color(0xFF2E9E6B);

  /// 当前视图缩放倍率与平移偏移（视口坐标系：display = content * _scale + _offset）
  double _scale = 1.0;
  Offset _offset = Offset.zero;

  /// 双指缩放手势起始态
  bool _isViewportGesture = false;
  double _gestureStartScale = 1.0;
  Offset _gestureStartOffset = Offset.zero;
  Offset _gestureStartFocal = Offset.zero;

  /// 单指刚按下时的草稿快照：若用户紧接着放上第二根手指切入缩放，用来回滚误触的那一下。
  MaskDraft? _draftBeforeSinglePointer;
  bool _didNotifyGestureStart = false;

  /// 正在拖的矩形起点（归一化）
  Offset? _rectStart;

  /// 正在拉的角（null = 没在改大小）。
  _Corner? _resizeCorner;

  /// 改大小时**不动**的那个对角（归一化）
  Offset? _resizeAnchor;

  /// 正在画的笔迹（归一化点）。
  List<Offset>? _activePoints;

  /// 正在画这一笔所属的工具（防止中途状态混淆）
  MaskTool? _activeStrokeTool;

  @override
  void didUpdateWidget(covariant SelectionCanvas oldWidget) {
    super.didUpdateWidget(oldWidget);
    // 换图时自动复原缩放视野，避免停在上张图放大的角落
    if (oldWidget.bytes != widget.bytes ||
        oldWidget.imageSize != widget.imageSize) {
      _scale = 1.0;
      _offset = Offset.zero;
    }
  }

  void _resetViewport() {
    if (_scale == 1.0 && _offset == Offset.zero) return;
    setState(() {
      _scale = 1.0;
      _offset = Offset.zero;
    });
  }

  /// 约束平移偏移，保证放大后不会把整张图拖飞出视口。
  Offset _clampOffset(Offset offset, double scale, Size area) {
    if (scale <= 1.001) return Offset.zero;
    final minX = area.width * (1.0 - scale);
    final minY = area.height * (1.0 - scale);
    return Offset(
      offset.dx.clamp(minX, 0.0),
      offset.dy.clamp(minY, 0.0),
    );
  }

  void _clearDrawingState() {
    _rectStart = null;
    _resizeCorner = null;
    _resizeAnchor = null;
    _activePoints = null;
    _activeStrokeTool = null;
    _draftBeforeSinglePointer = null;
  }

  @override
  Widget build(BuildContext context) {
    final t = AppTokens.of(context);

    return LayoutBuilder(
      builder: (context, constraints) {
        final area = Size(constraints.maxWidth, constraints.maxHeight);
        final image = widget.imageSize;
        final fitScale = math.min(
          area.width / image.width,
          area.height / image.height,
        );
        final rendered = Size(image.width * fitScale, image.height * fitScale);
        final imageRect = Rect.fromLTWH(
          (area.width - rendered.width) / 2,
          (area.height - rendered.height) / 2,
          rendered.width,
          rendered.height,
        );

        final effectiveOffset = _clampOffset(_offset, _scale, area);

        /// 视口坐标 → 画布未缩放坐标
        Offset viewportToCanvas(Offset local) =>
            (local - effectiveOffset) / _scale;

        /// 画布未缩放坐标 → 视口坐标（用于拉角命中判定）
        Offset canvasToViewport(Offset canvasPoint) =>
            canvasPoint * _scale + effectiveOffset;

        Offset toNormalized(Offset local) {
          final canvasPoint = viewportToCanvas(local);
          final dx = (canvasPoint.dx - imageRect.left) / rendered.width;
          final dy = (canvasPoint.dy - imageRect.top) / rendered.height;
          return Offset(dx.clamp(0.0, 1.0), dy.clamp(0.0, 1.0));
        }

        /// 归一化笔宽：手指粗细 ÷ (渲染宽度 × 缩放倍率)。
        double normalizedWidth() =>
            (widget.brushSize / (rendered.width * _scale)).clamp(0.001, 2.0);

        /// 四个角在**视口坐标**里的位置，按 22 逻辑像素命中。
        Map<_Corner, Offset> cornersOf(Rect r) => <_Corner, Offset>{
          _Corner.topLeft: canvasToViewport(r.topLeft),
          _Corner.topRight: canvasToViewport(r.topRight),
          _Corner.bottomLeft: canvasToViewport(r.bottomLeft),
          _Corner.bottomRight: canvasToViewport(r.bottomRight),
        };

        _Corner? hitCorner(Offset local, Rect displayRect) {
          for (final entry in cornersOf(displayRect).entries) {
            if ((local - entry.value).distance <= 22) return entry.key;
          }
          return null;
        }

        /// 把「正在画的这一笔」同步进草稿。
        MaskDraft draftWithActiveStroke({required bool append}) {
          final pts = _activePoints;
          final strokeTool = _activeStrokeTool ?? widget.tool;
          if (pts == null || pts.isEmpty) return widget.draft;
          final stroke = MaskStroke(
            // ⚠ 必须复制，不能直接传 `pts`（保持 @immutable 与重绘检测有效）。
            points: List<Offset>.of(pts),
            width: normalizedWidth(),
            erase: strokeTool == MaskTool.eraser,
          );
          switch (strokeTool) {
            case MaskTool.brush:
              return append
                  ? widget.draft.addingStroke(stroke)
                  : widget.draft.replacingLastStroke(stroke);
            case MaskTool.protect:
              return append
                  ? widget.draft.addingProtectStroke(stroke)
                  : widget.draft.replacingLastProtectStroke(stroke);
            case MaskTool.eraser:
              return append
                  ? widget.draft.addingEraseStroke(stroke)
                  : widget.draft.replacingLastEraseStroke(stroke);
            case MaskTool.rect:
              return widget.draft;
          }
        }

        final hintText = switch (widget.tool) {
          MaskTool.rect => '框选水印 · 可拉角调整 · 双指缩放',
          MaskTool.brush => '涂抹水印区域 · 双指可放大精描',
          MaskTool.protect => '涂抹绿色保护主体边缘 · 防止修坏轮廓',
          MaskTool.eraser => '擦除多余的水印或保护涂抹',
        };

        return GestureDetector(
          behavior: HitTestBehavior.opaque,
          onScaleStart: (details) {
            if (details.pointerCount >= 2) {
              _isViewportGesture = true;
              _gestureStartScale = _scale;
              _gestureStartOffset = effectiveOffset;
              _gestureStartFocal = details.localFocalPoint;
              _clearDrawingState();
              return;
            }

            _isViewportGesture = false;
            _draftBeforeSinglePointer = widget.draft;
            _didNotifyGestureStart = true;
            widget.onGestureStart?.call();

            final local = details.localFocalPoint;
            final p = toNormalized(local);
            switch (widget.tool) {
              case MaskTool.rect:
                final rect = widget.draft.rect;
                if (rect != null) {
                  final display = Rect.fromLTWH(
                    imageRect.left + rect.left * rendered.width,
                    imageRect.top + rect.top * rendered.height,
                    rect.width * rendered.width,
                    rect.height * rendered.height,
                  );
                  final corner = hitCorner(local, display);
                  if (corner != null) {
                    _resizeCorner = corner;
                    _resizeAnchor = corner.opposite(rect);
                    return;
                  }
                }
                _rectStart = p;
                widget.onDraftChanged(widget.draft.copyWith(clearRect: true));
              case MaskTool.brush:
              case MaskTool.protect:
              case MaskTool.eraser:
                _activeStrokeTool = widget.tool;
                _activePoints = <Offset>[p];
                widget.onDraftChanged(draftWithActiveStroke(append: true));
            }
          },
          onScaleUpdate: (details) {
            // 单指刚落下紧接着双指缩放：平滑切到视口缩放，并撤销第一指落下的误触草稿
            if (details.pointerCount >= 2) {
              if (!_isViewportGesture) {
                final rollback = _draftBeforeSinglePointer;
                _clearDrawingState();
                if (rollback != null && rollback != widget.draft) {
                  widget.onDraftChanged(rollback);
                }
                if (_didNotifyGestureStart) {
                  _didNotifyGestureStart = false;
                  widget.onGestureEnd?.call();
                }
                _isViewportGesture = true;
                _gestureStartScale = _scale;
                _gestureStartOffset = effectiveOffset;
                _gestureStartFocal = details.localFocalPoint;
                return;
              }
              final nextScale = (_gestureStartScale * details.scale).clamp(
                _minScale,
                _maxScale,
              );
              final focalInCanvas =
                  (_gestureStartFocal - _gestureStartOffset) /
                  _gestureStartScale;
              final rawOffset =
                  details.localFocalPoint - focalInCanvas * nextScale;
              setState(() {
                _scale = nextScale;
                _offset = _clampOffset(rawOffset, nextScale, area);
              });
              return;
            }

            if (_isViewportGesture) return;

            final current = toNormalized(details.localFocalPoint);
            switch (widget.tool) {
              case MaskTool.rect:
                final anchor = _resizeAnchor;
                if (_resizeCorner != null && anchor != null) {
                  widget.onDraftChanged(
                    widget.draft.copyWith(
                      rect: Rect.fromLTRB(
                        math.min(anchor.dx, current.dx),
                        math.min(anchor.dy, current.dy),
                        math.max(anchor.dx, current.dx),
                        math.max(anchor.dy, current.dy),
                      ),
                    ),
                  );
                  return;
                }
                final start = _rectStart;
                if (start == null) return;
                widget.onDraftChanged(
                  widget.draft.copyWith(
                    rect: Rect.fromLTRB(
                      math.min(start.dx, current.dx),
                      math.min(start.dy, current.dy),
                      math.max(start.dx, current.dx),
                      math.max(start.dy, current.dy),
                    ),
                  ),
                );
              case MaskTool.brush:
              case MaskTool.protect:
              case MaskTool.eraser:
                final pts = _activePoints;
                if (pts == null) return;
                // 放大后把去抖阈值同步缩小，保证放大精描跟手不丢点
                final minStep = 0.002 / _scale;
                if ((current - pts.last).distance < minStep) return;
                pts.add(current);
                widget.onDraftChanged(draftWithActiveStroke(append: false));
            }
          },
          onScaleEnd: (_) {
            final wasViewport = _isViewportGesture;
            _isViewportGesture = false;
            _clearDrawingState();
            if (!wasViewport && _didNotifyGestureStart) {
              _didNotifyGestureStart = false;
              widget.onGestureEnd?.call();
            } else {
              _didNotifyGestureStart = false;
            }
          },
          child: Stack(
            children: [
              Transform(
                transform: Matrix4.identity()
                  ..translateByDouble(
                    effectiveOffset.dx,
                    effectiveOffset.dy,
                    0,
                    1,
                  )
                  ..scaleByDouble(_scale, _scale, 1, 1),
                child: Stack(
                  children: [
                    Positioned.fromRect(
                      rect: imageRect,
                      child: Image.memory(
                        widget.bytes,
                        fit: BoxFit.fill,
                        gaplessPlayback: true,
                        filterQuality: FilterQuality.medium,
                      ),
                    ),
                    Positioned.fromRect(
                      rect: imageRect,
                      child: IgnorePointer(
                        child: CustomPaint(
                          painter: _DraftPainter(
                            draft: draftWithActiveStroke(append: false),
                            color: t.flame,
                            protectColor: _protectColor,
                            scale: _scale,
                          ),
                        ),
                      ),
                    ),
                  ],
                ),
              ),
              if (_scale > 1.01)
                Positioned(
                  top: 8,
                  right: 8,
                  child: Material(
                    color: Colors.black.withValues(alpha: 0.64),
                    borderRadius: BorderRadius.circular(999),
                    child: InkWell(
                      borderRadius: BorderRadius.circular(999),
                      onTap: _resetViewport,
                      child: Padding(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 10,
                          vertical: 5,
                        ),
                        child: Row(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            Text(
                              '${_scale.toStringAsFixed(1)}×',
                              style: const TextStyle(
                                fontSize: 11.5,
                                fontWeight: FontWeight.w600,
                                color: Colors.white,
                              ),
                            ),
                            const SizedBox(width: 6),
                            const Text(
                              '复位',
                              style: TextStyle(
                                fontSize: 11.5,
                                color: Colors.white70,
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                  ),
                ),
              if (!widget.draft.hasAnyAnnotation &&
                  _activePoints == null &&
                  _scale <= 1.01 &&
                  (area.height - imageRect.bottom) >= 26)
                Positioned(
                  left: 12,
                  right: 12,
                  bottom: 8,
                  child: IgnorePointer(
                    child: Center(
                      child: Container(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 12,
                          vertical: 4,
                        ),
                        decoration: BoxDecoration(
                          color: Colors.black.withValues(alpha: 0.56),
                          borderRadius: BorderRadius.circular(999),
                        ),
                        child: Text(
                          hintText,
                          textAlign: TextAlign.center,
                          style: const TextStyle(
                            fontSize: 11.5,
                            color: Colors.white,
                          ),
                        ),
                      ),
                    ),
                  ),
                ),
            ],
          ),
        );
      },
    );
  }
}

/// 把草稿（水印选区 + 主体保护区）画在图片**显示矩形**内（与图片 1:1 对齐）。
class _DraftPainter extends CustomPainter {
  _DraftPainter({
    required this.draft,
    required this.color,
    required this.protectColor,
    required this.scale,
  });

  final MaskDraft draft;
  final Color color;
  final Color protectColor;
  final double scale;

  @override
  void paint(Canvas canvas, Size size) {
    final rect = draft.rect;
    if (rect != null && rect.width > 0 && rect.height > 0) {
      final display = Rect.fromLTRB(
        rect.left * size.width,
        rect.top * size.height,
        rect.right * size.width,
        rect.bottom * size.height,
      );
      canvas.drawRect(
        display,
        Paint()..color = color.withValues(alpha: 0.14),
      );
      canvas.drawRect(
        display,
        Paint()
          ..color = color
          ..style = PaintingStyle.stroke
          ..strokeWidth = (2 / scale).clamp(0.5, 2.0),
      );
      final handleSize = (8 / scale).clamp(3.0, 8.0);
      for (final corner in <Offset>[
        display.topLeft,
        display.topRight,
        display.bottomLeft,
        display.bottomRight,
      ]) {
        canvas.drawRect(
          Rect.fromCenter(
            center: corner,
            width: handleSize,
            height: handleSize,
          ),
          Paint()..color = color,
        );
      }
    }

    if (draft.strokes.isNotEmpty) {
      _paintStrokeLayer(
        canvas: canvas,
        size: size,
        strokes: draft.strokes,
        tint: color.withValues(alpha: 0.55),
      );
    }

    if (draft.protectStrokes.isNotEmpty) {
      _paintStrokeLayer(
        canvas: canvas,
        size: size,
        strokes: draft.protectStrokes,
        tint: protectColor.withValues(alpha: 0.50),
      );
    }
  }

  void _paintStrokeLayer({
    required Canvas canvas,
    required Size size,
    required List<MaskStroke> strokes,
    required Color tint,
  }) {
    // 橡皮要「擦掉」已画的预览，saveLayer 隔离图层避免把底下图片一起挖空。
    canvas.saveLayer(Offset.zero & size, Paint());
    for (final stroke in strokes) {
      if (stroke.points.isEmpty) continue;
      final paint = Paint()
        ..color = tint
        ..style = PaintingStyle.stroke
        ..strokeCap = StrokeCap.round
        ..strokeJoin = StrokeJoin.round
        ..strokeWidth = (stroke.width * size.width).clamp(1.0, size.width)
        ..blendMode = stroke.erase ? BlendMode.clear : BlendMode.srcOver;

      if (stroke.points.length == 1) {
        final p = _toDisplay(stroke.points.first, size);
        canvas.drawPoints(PointMode.points, <Offset>[p], paint);
        continue;
      }
      final path = Path();
      final first = _toDisplay(stroke.points.first, size);
      path.moveTo(first.dx, first.dy);
      for (final p in stroke.points.skip(1)) {
        final d = _toDisplay(p, size);
        path.lineTo(d.dx, d.dy);
      }
      canvas.drawPath(path, paint);
    }
    canvas.restore();
  }

  Offset _toDisplay(Offset normalized, Size size) =>
      Offset(normalized.dx * size.width, normalized.dy * size.height);

  @override
  bool shouldRepaint(_DraftPainter old) =>
      old.draft != draft ||
      old.color != color ||
      old.protectColor != protectColor ||
      old.scale != scale;
}

/// 选框的四个角。
enum _Corner {
  topLeft,
  topRight,
  bottomLeft,
  bottomRight;

  /// 拖本角时保持不动的对角（归一化坐标）。
  Offset opposite(Rect rect) => switch (this) {
    _Corner.topLeft => rect.bottomRight,
    _Corner.topRight => rect.bottomLeft,
    _Corner.bottomLeft => rect.topRight,
    _Corner.bottomRight => rect.topLeft,
  };
}

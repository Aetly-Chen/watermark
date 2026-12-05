import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../../core/theme/app_tokens.dart';
import '../../../../core/widgets/app_card.dart';
import '../../application/history_providers.dart';
import '../../domain/history_item.dart';
import 'history_thumb.dart';

/// 删除单条历史记录并弹出提示（首页「最近处理」与历史页共用）。
Future<void> deleteHistoryRecord(
  BuildContext context,
  WidgetRef ref,
  HistoryItem item,
) async {
  final messenger = ScaffoldMessenger.of(context);
  await ref.read(historyItemsProvider.notifier).remove(item.id);
  messenger
    ..hideCurrentSnackBar()
    ..showSnackBar(
      SnackBar(content: Text('已删除「${item.title}」，相册里的成品未受影响')),
    );
}

/// 历史列表项。首页「最近处理」和历史页共用同一个组件，避免两处样式漂移。
///
/// 当提供 [onDelete] 时，同时支持两种删除交互：
/// 1. 长按卡片弹出确认删除弹窗；
/// 2. 向左滑动露出右侧「删除」按钮，点击后直接删除。
class HistoryTile extends StatefulWidget {
  const HistoryTile({
    required this.item,
    super.key,
    this.onTap,
    this.onDelete,
  });

  final HistoryItem item;
  final VoidCallback? onTap;
  final VoidCallback? onDelete;

  @override
  State<HistoryTile> createState() => _HistoryTileState();
}

class _HistoryTileState extends State<HistoryTile>
    with SingleTickerProviderStateMixin {
  static const double _actionWidth = 84;
  static const double _openThreshold = _actionWidth * 0.4;
  static const double _flingVelocity = -300;

  late final AnimationController _controller;
  Animation<double>? _animation;
  double _offset = 0;

  bool get _isOpen => _offset <= -_actionThresholdEpsilon;
  static const double _actionThresholdEpsilon = 1.0;

  @override
  void initState() {
    super.initState();
    _controller = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 180),
    )..addListener(() {
        final anim = _animation;
        if (anim != null) {
          setState(() => _offset = anim.value);
        }
      });
  }

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  void _animateTo(double target) {
    _controller.stop();
    _animation = Tween<double>(begin: _offset, end: target).animate(
      CurvedAnimation(parent: _controller, curve: Curves.easeOutCubic),
    );
    _controller.forward(from: 0);
  }

  void _close() {
    if (_offset != 0) _animateTo(0);
  }

  void _handleDragUpdate(DragUpdateDetails details) {
    _controller.stop();
    final next = (_offset + details.delta.dx).clamp(-_actionWidth, 0.0);
    if (next != _offset) {
      setState(() => _offset = next);
    }
  }

  void _handleDragEnd(DragEndDetails details) {
    final vx = details.primaryVelocity ?? 0;
    final shouldOpen = vx < _flingVelocity ||
        (vx <= _flingVelocity.abs() && _offset <= -_openThreshold);
    _animateTo(shouldOpen ? -_actionWidth : 0.0);
  }

  Future<void> _confirmLongPressDelete() async {
    final onDelete = widget.onDelete;
    if (onDelete == null) return;
    _close();

    final t = AppTokens.of(context);
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        backgroundColor: t.paper,
        title: Text(
          '删除这条记录？',
          style: TextStyle(
            fontSize: 16,
            fontWeight: FontWeight.w600,
            color: t.ink,
          ),
        ),
        content: Text(
          '「${widget.item.title}」将从列表移除，相册里的成品文件不会被动。',
          style: TextStyle(fontSize: 13, height: 1.6, color: t.ink2),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(dialogContext).pop(false),
            child: Text('取消', style: TextStyle(color: t.ink3)),
          ),
          TextButton(
            onPressed: () => Navigator.of(dialogContext).pop(true),
            child: Text('删除', style: TextStyle(color: t.danger)),
          ),
        ],
      ),
    );
    if (confirmed == true) {
      onDelete();
    }
  }

  @override
  Widget build(BuildContext context) {
    final t = AppTokens.of(context);
    final item = widget.item;
    final isVideo = item.kind == HistoryKind.video;
    final ok = item.status == TaskStatus.succeeded;
    final canDelete = widget.onDelete != null;

    final card = AppCard(
      onTap: canDelete && _isOpen ? _close : widget.onTap,
      onLongPress: canDelete ? _confirmLongPressDelete : null,
      padding: const EdgeInsets.all(12),
      child: Row(
        children: [
          // 有缩略图就显示成果本身；没有（老记录 / 生成失败）退回图标。
          SizedBox(
            width: 56,
            height: 56,
            child: HistoryThumb(item: item, radius: 10),
          ),
          const SizedBox(width: 12),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  item.title,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(
                    fontSize: 14.5,
                    height: 1.25,
                    fontWeight: FontWeight.w600,
                    color: t.ink,
                  ),
                ),
                const SizedBox(height: 5),
                Row(
                  children: [
                    Text(
                      isVideo ? '视频修复' : '图片修复',
                      style: TextStyle(fontSize: 12, color: t.ink2),
                    ),
                    const SizedBox(width: 6),
                    _StatusTag(label: item.status.label, highlight: ok),
                    const SizedBox(width: 6),
                    Flexible(
                      child: Text(
                        item.timeLabelAt(DateTime.now()),
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(
                          fontSize: 12,
                          color: t.ink3,
                          fontFeatures: const [FontFeature.tabularFigures()],
                        ),
                      ),
                    ),
                  ],
                ),
                const SizedBox(height: 4),
                Text(
                  item.metaLabel,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(
                    fontSize: 11.5,
                    color: t.ink3,
                    fontFeatures: const [FontFeature.tabularFigures()],
                  ),
                ),
              ],
            ),
          ),
          const SizedBox(width: 8),
          Icon(Icons.chevron_right_rounded, color: t.ink3, size: 20),
        ],
      ),
    );

    if (!canDelete) return card;

    final radius = BorderRadius.circular(AppTokens.radiusCard);
    return ClipRRect(
      borderRadius: radius,
      child: Stack(
        children: [
          if (_offset < 0)
            Positioned.fill(
              child: DecoratedBox(
                decoration: BoxDecoration(color: t.danger),
                child: Align(
                  alignment: Alignment.centerRight,
                  child: SizedBox(
                    width: _actionWidth,
                    height: double.infinity,
                    child: Material(
                      color: Colors.transparent,
                      child: InkWell(
                        key: ValueKey('history-delete-${item.id}'),
                        onTap: () {
                          _close();
                          widget.onDelete?.call();
                        },
                        splashColor: Colors.white.withValues(alpha: 0.20),
                        highlightColor: Colors.white.withValues(alpha: 0.10),
                        child: const Column(
                          mainAxisAlignment: MainAxisAlignment.center,
                          children: [
                            Icon(
                              Icons.delete_outline_rounded,
                              color: Colors.white,
                              size: 20,
                            ),
                            SizedBox(height: 3),
                            Text(
                              '删除',
                              style: TextStyle(
                                fontSize: 12,
                                fontWeight: FontWeight.w600,
                                color: Colors.white,
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                  ),
                ),
              ),
            ),
          GestureDetector(
            behavior: HitTestBehavior.translucent,
            onHorizontalDragUpdate: _handleDragUpdate,
            onHorizontalDragEnd: _handleDragEnd,
            child: Transform.translate(
              offset: Offset(_offset, 0),
              child: card,
            ),
          ),
        ],
      ),
    );
  }
}

class _StatusTag extends StatelessWidget {
  const _StatusTag({required this.label, required this.highlight});

  final String label;
  final bool highlight;

  @override
  Widget build(BuildContext context) {
    final t = AppTokens.of(context);
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 2),
      decoration: BoxDecoration(
        color: highlight ? t.flameSoft : t.track,
        borderRadius: BorderRadius.circular(6),
        border: Border.all(
          color: highlight ? t.flame.withValues(alpha: 0.20) : t.line,
        ),
      ),
      child: Text(
        label,
        style: TextStyle(
          fontSize: 11,
          height: 1.25,
          fontWeight: FontWeight.w600,
          color: highlight ? t.flameTxt : t.ink2,
        ),
      ),
    );
  }
}

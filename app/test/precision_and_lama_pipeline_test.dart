import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:watermark_remover/core/media/media_channel.dart';
import 'package:watermark_remover/core/processing/mask_plan.dart';
import 'package:watermark_remover/core/processing/processing_request.dart';
import 'package:watermark_remover/core/theme/app_theme.dart';
import 'package:watermark_remover/features/image_editor/application/image_edit_controller.dart';
import 'package:watermark_remover/features/image_editor/domain/mask_draft.dart';
import 'package:watermark_remover/features/image_editor/presentation/image_editor_page.dart';

/// 1×1 合法 PNG 静态字节（避免在 testWidgets FakeAsync 下调用 dart:ui toByteData 挂起）。
final Uint8List _samplePngBytes = Uint8List.fromList(const <int>[
  0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
  0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
  0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
  0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4,
  0x89, 0x00, 0x00, 0x00, 0x0D, 0x49, 0x44, 0x41,
  0x54, 0x78, 0x9C, 0x63, 0x60, 0x60, 0xF8, 0x0F,
  0x00, 0x01, 0x04, 0x01, 0x00, 0x18, 0xDD, 0x8D,
  0xB1, 0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E,
  0x44, 0xAE, 0x42, 0x60, 0x82,
]);

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  group('阶段 1：主体保护草稿与请求契约', () {
    test('只涂主体保护不算水印选区，但允许清除；纯涂抹标记 fineMask', () {
      const protectStroke = MaskStroke(
        points: <Offset>[Offset(0.2, 0.2), Offset(0.3, 0.3)],
        width: 0.03,
      );
      const watermarkStroke = MaskStroke(
        points: <Offset>[Offset(0.5, 0.5), Offset(0.6, 0.5)],
        width: 0.02,
      );

      final protectOnly = const MaskDraft.empty().addingProtectStroke(
        protectStroke,
      );
      expect(protectOnly.hasProtect, isTrue);
      expect(protectOnly.hasMask, isFalse);
      expect(protectOnly.hasAnyAnnotation, isTrue);
      expect(protectOnly.isBrushOnly, isFalse);

      final fineBoth = protectOnly.addingStroke(watermarkStroke);
      expect(fineBoth.hasMask, isTrue);
      expect(fineBoth.hasProtect, isTrue);
      expect(fineBoth.isBrushOnly, isTrue);

      final withRect = fineBoth.copyWith(
        rect: const Rect.fromLTWH(0.1, 0.1, 0.2, 0.2),
      );
      expect(withRect.isBrushOnly, isFalse);

      final label = maskLabel(
        ImageEditState(draft: fineBoth, imageSize: const Size(1000, 800)),
      );
      expect(label, contains('涂抹 1 笔'));
      expect(label, contains('保护 1 笔'));
    });

    test('ProcessingRequest 透传 method / protectMaskPath / fineMask', () {
      final req = ProcessingRequest(
        taskId: 't-precision',
        inputPath: '/in.png',
        outputPath: '/out.png',
        mediaKind: MediaKind.image,
        plan: MaskPlan.fixed(maskPath: '/mask.png'),
        method: ImageRepairMethod.translucent.channelValue,
        protectMaskPath: '/protect.png',
        fineMask: true,
      );
      final map = req.toChannelMap();
      expect(map['method'], 'translucent');
      expect(map['protectMaskPath'], '/protect.png');
      expect(map['fineMask'], isTrue);
    });
  });

  group('阶段 2：LaMa 按需下载状态机与编辑页 UI', () {
    const channel = MethodChannel(kMediaChannelName);

    tearDown(() {
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(channel, null);
    });

    test('切换到精细 LaMa 未下载时禁用修复；下载完成解锁，删除后回落未下载', () async {
      var installed = false;
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(channel, (call) async {
            switch (call.method) {
              case 'getModelStatus':
                return <String, Object?>{
                  'modelId': 'lama',
                  'installed': installed,
                  'sizeBytes': installed ? 208000000 : 0,
                  'estimatedBytes': 208000000,
                };
              case 'downloadModel':
                installed = true;
                return <String, Object?>{
                  'modelId': 'lama',
                  'installed': true,
                  'sizeBytes': 208000000,
                  'estimatedBytes': 208000000,
                };
              case 'deleteModel':
                installed = false;
                return <String, Object?>{
                  'modelId': 'lama',
                  'installed': false,
                  'sizeBytes': 0,
                  'estimatedBytes': 208000000,
                };
              default:
                return null;
            }
          });

      final container = ProviderContainer();
      addTearDown(container.dispose);

      final notifier = container.read(imageEditControllerProvider.notifier);
      final png = _samplePngBytes;
      notifier.setDraft(
        const MaskDraft(rect: Rect.fromLTWH(0.2, 0.2, 0.2, 0.2)),
      );
      // 模拟加载图片并框选
      container.read(imageEditControllerProvider.notifier).state = container
          .read(imageEditControllerProvider)
          .copyWith(source: png, imageSize: const Size(16, 16));

      expect(container.read(imageEditControllerProvider).canRun, isTrue);

      notifier.setRepairMethod(ImageRepairMethod.lama);
      await Future<void>.delayed(const Duration(milliseconds: 20));

      var s = container.read(imageEditControllerProvider);
      expect(s.needsLamaDownload, isTrue);
      expect(s.canRun, isFalse);

      await notifier.downloadLamaModel();
      s = container.read(imageEditControllerProvider);
      expect(s.lamaInstalled, isTrue);
      expect(s.needsLamaDownload, isFalse);
      expect(s.canRun, isTrue);

      await notifier.deleteLamaModel();
      s = container.read(imageEditControllerProvider);
      expect(s.lamaInstalled, isFalse);
      expect(s.canRun, isFalse);
    });

    testWidgets('图片编辑页露出保护工具与三种修复模式，320×568 窄屏切精细 LaMa 不溢出', (tester) async {
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(channel, (call) async {
            if (call.method == 'getModelStatus') {
              return <String, Object?>{
                'modelId': 'lama',
                'installed': false,
                'sizeBytes': 0,
                'estimatedBytes': 208000000,
              };
            }
            return null;
          });

      await tester.binding.setSurfaceSize(const Size(320, 568));
      addTearDown(() => tester.binding.setSurfaceSize(null));

      final png = _samplePngBytes;
      final container = ProviderContainer();
      addTearDown(container.dispose);

      container.read(imageEditControllerProvider.notifier).state =
          ImageEditState(
            source: png,
            sourceName: 'sample.png',
            imageSize: const Size(16, 16),
          );

      await tester.pumpWidget(
        UncontrolledProviderScope(
          container: container,
          child: MaterialApp(
            theme: AppTheme.light(),
            home: const ImageEditorPage(),
          ),
        ),
      );
      await tester.pump();

      expect(find.text('保护'), findsOneWidget);
      expect(find.text('快速 AI'), findsOneWidget);
      expect(find.text('精细 LaMa'), findsOneWidget);
      expect(find.text('半透明/浮雕'), findsOneWidget);

      await tester.tap(find.text('精细 LaMa'));
      await tester.pumpAndSettle();

      expect(find.text('下载精细模型'), findsOneWidget);
      expect(tester.takeException(), isNull);
    });

    test('continueFromResult 读取修复产物作为下一轮输入，保留最初原图供对比', () async {
      final tmpDir = await Directory.systemTemp.createTemp('wm_continue_');
      addTearDown(() => tmpDir.delete(recursive: true));
      final resultFile = File('${tmpDir.path}/out_1.png');
      final round2Bytes = Uint8List.fromList(<int>[..._samplePngBytes, 0x00]);
      await resultFile.writeAsBytes(round2Bytes, flush: true);

      final container = ProviderContainer();
      addTearDown(container.dispose);

      final notifier = container.read(imageEditControllerProvider.notifier);
      notifier.state = ImageEditState(
        source: _samplePngBytes,
        initialSource: _samplePngBytes,
        sourceName: 'skirt.jpg',
        imageSize: const Size(16, 16),
        draft: const MaskDraft(rect: Rect.fromLTWH(0.2, 0.2, 0.2, 0.2)),
        resultPath: resultFile.path,
      );

      await notifier.continueFromResult();
      final next = container.read(imageEditControllerProvider);
      expect(next.editRound, 2);
      expect(next.source, round2Bytes);
      expect(next.initialSource, _samplePngBytes);
      expect(next.resultPath, isNull);
      expect(next.draft.isEmpty, isTrue);
    });
  });

  group('跨语言 Kotlin 契约守卫（阶段 1 + 阶段 2）', () {
    test('ImageProcessor.kt 具备 Lab 色度边缘阻断膨胀、保护锁死与双极性浮雕剥离逻辑', () {
      final src = File(
        'android/app/src/main/kotlin/cn/shuiyin/watermark_remover/media/ImageProcessor.kt',
      ).readAsStringSync();
      expect(src, contains('fun edgeAwareDilateMask'));
      expect(src, contains('COLOR_BGR2Lab'));
      expect(src, contains('Imgproc.medianBlur'));
      expect(src, contains('Imgproc.bilateralFilter'));
      expect(src, contains('fun subtractProtectMask'));
      expect(src, contains('fun removeTranslucentWatermark'));
      expect(src, contains('"translucent" ->'));
      expect(src, contains('"lama" ->'));
    });

    test('LamaInpainter.kt、OnnxSessionManager.kt 与 ModelDownloadManager.kt 守住关键契约', () {
      final lama = File(
        'android/app/src/main/kotlin/cn/shuiyin/watermark_remover/media/LamaInpainter.kt',
      ).readAsStringSync();
      expect(lama, contains('OnnxSessionManager.acquire'));
      expect(lama, contains('inspectModelSpec'));
      expect(lama, contains('maskFloats.put(1.0f)'));
      expect(lama, contains('maskFloats.put(0.0f)'));

      final mgr = File(
        'android/app/src/main/kotlin/cn/shuiyin/watermark_remover/media/OnnxSessionManager.kt',
      ).readAsStringSync();
      expect(mgr, contains('setCPUArenaAllocator(false)'));
      expect(mgr, contains('releaseLocked()'));

      final dl = File(
        'android/app/src/main/kotlin/cn/shuiyin/watermark_remover/media/ModelDownloadManager.kt',
      ).readAsStringSync();
      expect(dl, contains('verifyOnnxFile'));
      expect(dl, contains('renameTo(target)'));

      final manifest = File(
        'android/app/src/main/AndroidManifest.xml',
      ).readAsStringSync();
      expect(manifest, contains('android.permission.INTERNET'));
    });
  });
}

package cn.shuiyin.watermark_remover.media

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.util.Log
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/**
 * 基于开源 Big-LaMa（FFC 傅里叶卷积）ONNX 模型的端侧高精度图像修复引擎。
 *
 * 与 MI-GAN 的差异与优势：
 * - LaMa 使用快速傅里叶卷积（FFC），拥有全局感受野，在复杂主体轮廓、直线、建筑纹理与重复结构上
 *   连续性远优于轻量 MI-GAN；
 * - 模型文件由 [ModelDownloadManager] 按需下载至 `filesDir/models/lama_fp32.onnx`，不占用主 APK 体积；
 * - 与 MI-GAN 共享 [OnnxSessionManager] 互斥会话，防止移动端同时常驻双模型触发 OOM。
 *
 * 契约适配：
 * - 动态自省 `session.inputInfo` 中的输入尺寸（兼容 512×512 与 800×800 两种常见导出版本）；
 * - 输入 `image`: `[1, 3, H, W]` `FLOAT32` RGB 归一化到 `[0.0, 1.0]`；
 * - 输入 `mask`:  `[1, 1, H, W]` `FLOAT32`，极性 **`1.0 = 待修复水印`，`0.0 = 保留原图`**；
 * - 输出自动识别 `[0, 1]` 与 `[0, 255]` 两种值域并还原为 `CV_8UC3` BGR。
 */
object LamaInpainter {
    private const val TAG = "WmLamaInpainter"
    private const val DEFAULT_INPUT_SIZE = 512
    private const val CLUSTER_MERGE_GAP = 72

    /** 检查 LaMa 模型是否已按需下载就绪。 */
    fun isAvailable(context: Context): Boolean =
        ModelDownloadManager.isInstalled(context, ModelDownloadManager.MODEL_LAMA)

    /**
     * 使用 LaMa 对 8UC3 BGR 图像执行精细去水印修复（返回新的 BGR Mat，调用方负责 release）。
     *
     * @param protectMask 可选主体保护掩膜（`CV_8UC1`，白色 > 127 表示禁止修改的主体区域）
     */
    fun inpaintBgr(
        context: Context,
        srcBgr: Mat,
        mask: Mat,
        growPx: Int = 3,
        featherPx: Int = 3,
        protectMask: Mat? = null,
        edgeAwareGrow: Boolean = true,
    ): Mat {
        require(srcBgr.type() == CvType.CV_8UC3) {
            "LamaInpainter 只接受 8UC3 BGR，收到 type=${srcBgr.type()}"
        }
        require(mask.type() == CvType.CV_8UC1) {
            "LamaInpainter 的 mask 只接受 8UC1，收到 type=${mask.type()}"
        }
        require(srcBgr.size() == mask.size()) {
            "BGR ${srcBgr.cols()}x${srcBgr.rows()} 与 Mask ${mask.cols()}x${mask.rows()} 尺寸不一致"
        }
        if (!isAvailable(context)) {
            throw IllegalStateException("精细模型（LaMa）尚未下载，请先在编辑页点击下载后再使用")
        }

        val binaryMask = Mat()
        var workMask: Mat? = null
        try {
            Imgproc.threshold(mask, binaryMask, 127.0, 255.0, Imgproc.THRESH_BINARY)
            if (protectMask != null) {
                ImageProcessor.subtractProtectMask(binaryMask, protectMask)
            }
            if (Core.countNonZero(binaryMask) == 0) {
                return srcBgr.clone()
            }

            val clampedGrow = growPx.coerceIn(0, 10)
            workMask = if (clampedGrow > 0) {
                if (edgeAwareGrow) {
                    ImageProcessor.edgeAwareDilateMask(srcBgr, binaryMask, clampedGrow, protectMask)
                } else {
                    val grown = ImageProcessor.dilateMaskEllipse(binaryMask, clampedGrow)
                    if (protectMask != null) {
                        ImageProcessor.subtractProtectMask(grown, protectMask)
                    }
                    grown
                }
            } else {
                binaryMask.clone()
            }

            val clusters = extractClusterBoxes(workMask)
            if (clusters.isEmpty()) {
                return srcBgr.clone()
            }

            val modelPath = ModelDownloadManager.modelFile(context, ModelDownloadManager.MODEL_LAMA).absolutePath
            val session = OnnxSessionManager.acquire(ModelDownloadManager.MODEL_LAMA, modelPath)
            val spec = inspectModelSpec(session)
            Log.i(
                TAG,
                "LaMa 推理启动 clusters=${clusters.size} spec=${spec.inputWidth}x${spec.inputHeight} " +
                    "img=${spec.imageInputName} mask=${spec.maskInputName}",
            )

            val out = srcBgr.clone()
            val clampedFeather = featherPx.coerceIn(0, 10)
            for (clusterBox in clusters) {
                inpaintCluster(
                    session = session,
                    spec = spec,
                    srcBgr = srcBgr,
                    workMask = workMask,
                    protectMask = protectMask,
                    outBgr = out,
                    clusterBox = clusterBox,
                    featherPx = clampedFeather,
                )
            }
            return out
        } finally {
            binaryMask.release()
            workMask?.release()
        }
    }

    private data class ModelSpec(
        val imageInputName: String,
        val maskInputName: String,
        val inputWidth: Int,
        val inputHeight: Int,
    )

    private fun inspectModelSpec(session: OrtSession): ModelSpec {
        val names = session.inputNames.toList()
        val imageName = names.firstOrNull { it.contains("image", ignoreCase = true) }
            ?: names.firstOrNull()
            ?: "image"
        val maskName = names.firstOrNull { it.contains("mask", ignoreCase = true) }
            ?: names.getOrNull(1)
            ?: "mask"

        var targetH = DEFAULT_INPUT_SIZE
        var targetW = DEFAULT_INPUT_SIZE
        val info = session.inputInfo[imageName]?.info as? TensorInfo
        val shape = info?.shape
        if (shape != null && shape.size == 4) {
            val h = shape[2].toInt()
            val w = shape[3].toInt()
            if (h in 64..2048 && w in 64..2048) {
                targetH = h
                targetW = w
            }
        }
        return ModelSpec(
            imageInputName = imageName,
            maskInputName = maskName,
            inputWidth = targetW,
            inputHeight = targetH,
        )
    }

    private fun extractClusterBoxes(workMask: Mat): List<Rect> {
        val labels = Mat()
        val stats = Mat()
        val centroids = Mat()
        val rawBoxes = ArrayList<Rect>()
        try {
            val count = Imgproc.connectedComponentsWithStats(
                workMask,
                labels,
                stats,
                centroids,
                8,
                CvType.CV_32S,
            )
            for (i in 1 until count) {
                val x = stats.get(i, Imgproc.CC_STAT_LEFT)[0].toInt()
                val y = stats.get(i, Imgproc.CC_STAT_TOP)[0].toInt()
                val w = stats.get(i, Imgproc.CC_STAT_WIDTH)[0].toInt()
                val h = stats.get(i, Imgproc.CC_STAT_HEIGHT)[0].toInt()
                if (w > 0 && h > 0) {
                    rawBoxes.add(Rect(x, y, w, h))
                }
            }
        } finally {
            labels.release()
            stats.release()
            centroids.release()
        }
        if (rawBoxes.size <= 1) return rawBoxes

        val merged = ArrayList(rawBoxes)
        var changed = true
        while (changed) {
            changed = false
            var i = 0
            while (i < merged.size) {
                var j = i + 1
                while (j < merged.size) {
                    if (rectsOverlapWithGap(merged[i], merged[j], CLUSTER_MERGE_GAP)) {
                        merged[i] = unionRect(merged[i], merged[j])
                        merged.removeAt(j)
                        changed = true
                    } else {
                        j++
                    }
                }
                i++
            }
        }
        return merged
    }

    private fun rectsOverlapWithGap(a: Rect, b: Rect, gap: Int): Boolean {
        val ax0 = a.x - gap
        val ay0 = a.y - gap
        val ax1 = a.x + a.width + gap
        val ay1 = a.y + a.height + gap
        return ax0 <= b.x + b.width &&
            ax1 >= b.x &&
            ay0 <= b.y + b.height &&
            ay1 >= b.y
    }

    private fun unionRect(a: Rect, b: Rect): Rect {
        val x0 = min(a.x, b.x)
        val y0 = min(a.y, b.y)
        val x1 = max(a.x + a.width, b.x + b.width)
        val y1 = max(a.y + a.height, b.y + b.height)
        return Rect(x0, y0, x1 - x0, y1 - y0)
    }

    /** 截取尽量接近正方形的足量局部上下文，减少缩放到固定方形输入时的纵横比畸变。 */
    private fun computeSquareContextCrop(
        box: Rect,
        imgW: Int,
        imgH: Int,
        minEdge: Int,
    ): Rect {
        val pad = max(96, max(box.width, box.height) / 2)
        val side = max(max(box.width + pad * 2, box.height + pad * 2), minEdge)
        val desiredW = side.coerceAtMost(imgW)
        val desiredH = side.coerceAtMost(imgH)

        val cx = box.x + box.width / 2
        val cy = box.y + box.height / 2
        var x0 = cx - desiredW / 2
        var y0 = cy - desiredH / 2
        if (x0 + desiredW > imgW) x0 = imgW - desiredW
        if (y0 + desiredH > imgH) y0 = imgH - desiredH
        x0 = x0.coerceAtLeast(0)
        y0 = y0.coerceAtLeast(0)
        return Rect(
            x0,
            y0,
            desiredW.coerceAtMost(imgW - x0),
            desiredH.coerceAtMost(imgH - y0),
        )
    }

    private fun inpaintCluster(
        session: OrtSession,
        spec: ModelSpec,
        srcBgr: Mat,
        workMask: Mat,
        protectMask: Mat?,
        outBgr: Mat,
        clusterBox: Rect,
        featherPx: Int,
    ) {
        val cropRect = computeSquareContextCrop(
            clusterBox,
            srcBgr.cols(),
            srcBgr.rows(),
            minEdge = max(spec.inputWidth, spec.inputHeight),
        )
        if (cropRect.width <= 0 || cropRect.height <= 0) return

        val srcSub = srcBgr.submat(cropRect)
        val maskSub = workMask.submat(cropRect)
        val outSub = outBgr.submat(cropRect)
        val protectSub = protectMask?.submat(cropRect)

        val cropBgr = srcSub.clone()
        val cropMask = maskSub.clone()
        val cropProtect = protectSub?.clone()

        val feedBgr = Mat()
        val feedMask = Mat()
        var inferOut: Mat? = null
        val restoredCrop = Mat()
        try {
            val tw = spec.inputWidth
            val th = spec.inputHeight
            val interpDown = if (cropRect.width > tw || cropRect.height > th) {
                Imgproc.INTER_AREA
            } else {
                Imgproc.INTER_LINEAR
            }
            Imgproc.resize(cropBgr, feedBgr, Size(tw.toDouble(), th.toDouble()), 0.0, 0.0, interpDown)
            Imgproc.resize(cropMask, feedMask, Size(tw.toDouble(), th.toDouble()), 0.0, 0.0, Imgproc.INTER_NEAREST)

            val rawOut = runModel(session, spec, feedBgr, feedMask) ?: return
            inferOut = rawOut

            Imgproc.resize(
                rawOut,
                restoredCrop,
                Size(cropRect.width.toDouble(), cropRect.height.toDouble()),
                0.0,
                0.0,
                Imgproc.INTER_CUBIC,
            )

            ImageProcessor.blendMaskedRegion(
                src = cropBgr,
                repaired = restoredCrop,
                mask = cropMask,
                dst = outSub,
                featherPx = featherPx,
                protectMask = cropProtect,
            )
        } finally {
            restoredCrop.release()
            inferOut?.release()
            feedBgr.release()
            feedMask.release()
            cropProtect?.release()
            cropBgr.release()
            cropMask.release()
            protectSub?.release()
            srcSub.release()
            maskSub.release()
            outSub.release()
        }
    }

    private fun runModel(
        session: OrtSession,
        spec: ModelSpec,
        bgrMat: Mat,
        maskMat: Mat,
    ): Mat? {
        val w = bgrMat.cols()
        val h = bgrMat.rows()
        val planeSize = w * h

        val bgrCont = if (bgrMat.isContinuous) bgrMat else bgrMat.clone()
        val maskCont = if (maskMat.isContinuous) maskMat else maskMat.clone()
        val bgrBytes = ByteArray(planeSize * 3)
        val maskBytes = ByteArray(planeSize)
        try {
            bgrCont.get(0, 0, bgrBytes)
            maskCont.get(0, 0, maskBytes)
        } finally {
            if (bgrCont !== bgrMat) bgrCont.release()
            if (maskCont !== maskMat) maskCont.release()
        }

        // LaMa 掩膜极性：1.0f = 待修复水印，0.0f = 保留原图
        var holePixels = 0
        val maskFloats = ByteBuffer.allocateDirect(planeSize * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        for (i in 0 until planeSize) {
            val v = maskBytes[i].toInt() and 0xFF
            if (v > 127) {
                maskFloats.put(1.0f)
                holePixels++
            } else {
                maskFloats.put(0.0f)
            }
        }
        if (holePixels == 0) return null
        maskFloats.rewind()

        // 图像转 NCHW FLOAT32 RGB [0.0, 1.0]
        val imgFloats = ByteBuffer.allocateDirect(planeSize * 3 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        val inv255 = 1.0f / 255.0f
        val rPlane = FloatArray(planeSize)
        val gPlane = FloatArray(planeSize)
        val bPlane = FloatArray(planeSize)
        var srcIdx = 0
        for (i in 0 until planeSize) {
            bPlane[i] = (bgrBytes[srcIdx].toInt() and 0xFF) * inv255
            gPlane[i] = (bgrBytes[srcIdx + 1].toInt() and 0xFF) * inv255
            rPlane[i] = (bgrBytes[srcIdx + 2].toInt() and 0xFF) * inv255
            srcIdx += 3
        }
        imgFloats.put(rPlane)
        imgFloats.put(gPlane)
        imgFloats.put(bPlane)
        imgFloats.rewind()

        val env = OrtEnvironment.getEnvironment()
        var imgTensor: OnnxTensor? = null
        var maskTensor: OnnxTensor? = null
        var results: OrtSession.Result? = null
        try {
            imgTensor = OnnxTensor.createTensor(
                env,
                imgFloats,
                longArrayOf(1L, 3L, h.toLong(), w.toLong()),
            )
            maskTensor = OnnxTensor.createTensor(
                env,
                maskFloats,
                longArrayOf(1L, 1L, h.toLong(), w.toLong()),
            )
            results = session.run(
                mapOf(
                    spec.imageInputName to imgTensor,
                    spec.maskInputName to maskTensor,
                ),
            )

            val outTensor = results[0] as? OnnxTensor
                ?: throw IllegalStateException("LaMa 输出不是 OnnxTensor")
            val outFloats = outTensor.floatBuffer?.duplicate()
                ?: throw IllegalStateException("LaMa 输出 floatBuffer 为空")

            // 自检输出值域：部分导出版本输出 [0, 1]，Carve 标准导出输出 [0, 255]
            val totalFloats = planeSize * 3
            var maxAbs = 0.0f
            val step = max(1, totalFloats / 2048)
            var k = 0
            while (k < totalFloats) {
                val v = kotlin.math.abs(outFloats.get(k))
                if (v > maxAbs) maxAbs = v
                k += step
            }
            val scaleTo255 = if (maxAbs <= 2.0f) 255.0f else 1.0f

            val gOffset = planeSize
            val bOffset = planeSize * 2
            val outBgrBytes = ByteArray(planeSize * 3)
            var dstIdx = 0
            for (i in 0 until planeSize) {
                val r = (outFloats.get(i) * scaleTo255).toInt().coerceIn(0, 255)
                val g = (outFloats.get(gOffset + i) * scaleTo255).toInt().coerceIn(0, 255)
                val b = (outFloats.get(bOffset + i) * scaleTo255).toInt().coerceIn(0, 255)
                outBgrBytes[dstIdx] = b.toByte()
                outBgrBytes[dstIdx + 1] = g.toByte()
                outBgrBytes[dstIdx + 2] = r.toByte()
                dstIdx += 3
            }

            val outMat = Mat(h, w, CvType.CV_8UC3)
            outMat.put(0, 0, outBgrBytes)
            return outMat
        } finally {
            results?.close()
            imgTensor?.close()
            maskTensor?.close()
        }
    }
}

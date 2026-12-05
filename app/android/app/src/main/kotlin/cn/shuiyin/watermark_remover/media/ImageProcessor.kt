package cn.shuiyin.watermark_remover.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.os.SystemClock
import android.util.Log
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfPoint
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.photo.Photo
import java.io.File
import java.io.FileOutputStream

/**
 * 单帧图像去水印修复引擎。
 *
 * 修复策略：
 * - 默认优先使用端侧 AI 模型（MI-GAN ONNX）在局部上下文内生成自然背景结构，彻底避免传统扩散算法的马赛克与糊斑；
 * - 若未传入 `Context`、显式指定 `method="telea"` 或模型不可用时，安全降级为纯净 OpenCV Telea + 羽化过渡；
 * - 框外像素与原始 Alpha 通道 100% 保持原样，JPEG 源图保留高质量输出并完整迁移 EXIF 元数据。
 *
 * 契约（与 Dart 侧对齐，改这里必须同步改 MaskComposer）：
 * - inputPath / maskPath 都是 Flutter 已经「压平方向」的 PNG，尺寸必须一致；
 * - mask 白 = 需要修复；
 * - 输出 PNG 或 JPEG，尺寸与输入一致。
 */
object ImageProcessor {
    private const val TAG = "WmImageProcessor"

    /**
     * 细分后的 Mask 至少要占原框的 0.5%，否则认为「框里没抠出东西」→ 退回整框。
     * 太少会是噪声误判，修出来是零星几点；太多说明这区域本来就全是高频，细分没有意义。
     */
    private const val MIN_REFINED_RATIO = 0.005

    /** 传统 Telea 路径的自适应外扩范围（像素）。 */
    private const val MIN_GROW_PX = 2
    private const val MAX_GROW_PX = 6

    /** 传统路径与 AI 路径的边界羽化宽度（像素）。 */
    private const val FEATHER_PX = 3
    private const val MIGAN_FEATHER_PX = 4

    /** 输出 JPEG 的压缩质量。 */
    private const val JPEG_QUALITY = 98

    private val EXIF_COPY_TAGS = arrayOf(
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME,
        ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
        "OffsetTime",
        "OffsetTimeOriginal",
        "OffsetTimeDigitized",
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        "LensMake",
        "LensModel",
        ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_ISO_SPEED_RATINGS,
        ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
        ExifInterface.TAG_FLASH,
        ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_APERTURE_VALUE,
        ExifInterface.TAG_SHUTTER_SPEED_VALUE,
        ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
        ExifInterface.TAG_METERING_MODE,
        ExifInterface.TAG_LIGHT_SOURCE,
        ExifInterface.TAG_SCENE_CAPTURE_TYPE,
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_COLOR_SPACE,
        ExifInterface.TAG_IMAGE_DESCRIPTION,
        ExifInterface.TAG_ARTIST,
        ExifInterface.TAG_COPYRIGHT,
        ExifInterface.TAG_SOFTWARE,
        ExifInterface.TAG_USER_COMMENT,
    )

    class InvalidMaskException(message: String) : IllegalArgumentException(message)

    fun inpaint(
        inputPath: String,
        maskPath: String,
        outputPath: String,
        radius: Int,
        refine: Boolean = false,
        exifSourcePath: String? = null,
        context: Context? = null,
        method: String = "auto",
        protectMaskPath: String? = null,
        fineMask: Boolean = false,
    ): Map<String, Any> {
        val started = SystemClock.elapsedRealtime()

        // OpenCV 4.9 起官方 Maven 包用 initLocal()，不需要再手动拷 .so 到 jniLibs
        if (!OpenCVLoader.initLocal()) {
            throw IllegalStateException("OpenCV 初始化失败")
        }

        // detail 现在是**直接给用户看**的，不能带内部路径 —— 路径进日志，用户只看原因和建议
        val srcBitmap = BitmapFactory.decodeFile(inputPath)
            ?: run {
                Log.e(TAG, "decodeFile 失败：$inputPath")
                throw IllegalArgumentException(
                    "打不开这张图：格式系统不支持，或文件已损坏。换 JPG / PNG 再试。",
                )
            }
        val maskBitmap = BitmapFactory.decodeFile(maskPath)
            ?: run {
                Log.e(TAG, "decodeFile 失败：$maskPath")
                throw IllegalArgumentException("选区蒙版生成失败，请重新框选")
            }
        val protectBitmap = if (!protectMaskPath.isNullOrBlank() && File(protectMaskPath).exists()) {
            BitmapFactory.decodeFile(protectMaskPath)
        } else {
            null
        }

        if (srcBitmap.width != maskBitmap.width || srcBitmap.height != maskBitmap.height) {
            srcBitmap.recycle()
            maskBitmap.recycle()
            protectBitmap?.recycle()
            throw InvalidMaskException(
                "Mask 尺寸 ${maskBitmap.width}x${maskBitmap.height} " +
                    "与原图 ${srcBitmap.width}x${srcBitmap.height} 不一致",
            )
        }

        val srcRgba = Mat()
        val maskRgba = Mat()
        val rectMask = Mat()
        var protectRgba: Mat? = null
        var protectMask: Mat? = null
        var usedMask: Mat? = null
        val srcBgr = Mat()
        val dstRgba = Mat()
        try {
            Utils.bitmapToMat(srcBitmap, srcRgba)
            Utils.bitmapToMat(maskBitmap, maskRgba)

            if (protectBitmap != null &&
                protectBitmap.width == srcBitmap.width &&
                protectBitmap.height == srcBitmap.height
            ) {
                protectRgba = Mat()
                protectMask = Mat()
                Utils.bitmapToMat(protectBitmap, protectRgba)
                Imgproc.cvtColor(protectRgba, protectMask, Imgproc.COLOR_RGBA2GRAY)
                Imgproc.threshold(protectMask, protectMask, 127.0, 255.0, Imgproc.THRESH_BINARY)
                if (Core.countNonZero(protectMask) == 0) {
                    protectMask.release()
                    protectMask = null
                }
            }

            Imgproc.cvtColor(maskRgba, rectMask, Imgproc.COLOR_RGBA2GRAY)
            // 抗锯齿边缘会留下 1~254 的灰值，不阈值化会被当成「半修复」
            Imgproc.threshold(rectMask, rectMask, 127.0, 255.0, Imgproc.THRESH_BINARY)
            if (protectMask != null) {
                subtractProtectMask(rectMask, protectMask)
            }
            val rectArea = Core.countNonZero(rectMask)
            if (rectArea == 0) {
                throw InvalidMaskException("选区与保护区完全重叠，没有需要修复的水印区域")
            }

            // 框内细分（默认关闭）
            val finalMask: Mat
            if (refine) {
                usedMask = refineMask(srcRgba, rectMask)
                finalMask = usedMask
                val refinedArea = Core.countNonZero(finalMask)
                Log.i(
                    TAG,
                    "refine rect=$rectArea -> $refinedArea " +
                        "(${refinedArea * 100 / rectArea}%)",
                )
            } else {
                finalMask = rectMask
            }

            // 4 通道 → 3 通道，修复输入统一为 8UC3 BGR
            Imgproc.cvtColor(srcRgba, srcBgr, Imgproc.COLOR_RGBA2BGR)

            var usedEngine = "telea"
            var repaired: Mat? = null
            var changedRoi: Rect? = null

            // 纯细涂抹时按修复强度适度外扩（2..5px），既包住浮雕/抗锯齿投影边，又不吞大片主体
            val aiGrow = if (fineMask) {
                (radius / 3 + 1).coerceIn(2, 5)
            } else {
                (radius / 2 + 1).coerceIn(3, 8)
            }
            val aiFeather = if (fineMask) 2 else MIGAN_FEATHER_PX

            when (method) {
                "translucent" -> {
                    val translucentGrow = if (fineMask) {
                        (radius / 4 + 1).coerceIn(2, 4)
                    } else {
                        (radius / 3 + 1).coerceIn(2, 5)
                    }
                    repaired = removeTranslucentWatermark(
                        srcBgr = srcBgr,
                        mask = finalMask,
                        protectMask = protectMask,
                        growPx = translucentGrow,
                        radius = radius,
                    )
                    usedEngine = "translucent"
                    changedRoi = computeRoiWithMargin(
                        finalMask,
                        srcBgr.cols(),
                        srcBgr.rows(),
                        marginPx = translucentGrow + 6,
                    )
                }

                "lama" -> {
                    if (context == null || !LamaInpainter.isAvailable(context)) {
                        throw IllegalStateException("精细模型（LaMa）尚未下载，请先在编辑页点击下载")
                    }
                    repaired = LamaInpainter.inpaintBgr(
                        context = context,
                        srcBgr = srcBgr,
                        mask = finalMask,
                        growPx = aiGrow,
                        featherPx = aiFeather,
                        protectMask = protectMask,
                        edgeAwareGrow = true,
                    )
                    usedEngine = "lama"
                    changedRoi = computeRoiWithMargin(
                        finalMask,
                        srcBgr.cols(),
                        srcBgr.rows(),
                        marginPx = aiGrow + aiFeather + 2,
                    )
                }

                "telea" -> {
                    // 显式指定传统算法，走下方兜底路径
                }

                else -> {
                    if (context != null && MiganInpainter.isAvailable(context)) {
                        try {
                            repaired = MiganInpainter.inpaintBgr(
                                context = context,
                                srcBgr = srcBgr,
                                mask = finalMask,
                                growPx = aiGrow,
                                featherPx = aiFeather,
                                protectMask = protectMask,
                                edgeAwareGrow = true,
                            )
                            usedEngine = "migan"
                            changedRoi = computeRoiWithMargin(
                                finalMask,
                                srcBgr.cols(),
                                srcBgr.rows(),
                                marginPx = aiGrow + aiFeather + 2,
                            )
                        } catch (oom: OutOfMemoryError) {
                            throw oom
                        } catch (e: Throwable) {
                            Log.e(TAG, "MI-GAN 推理失败，降级使用 OpenCV TELEA: ${e.message}", e)
                            repaired?.release()
                            repaired = null
                        }
                    }
                }
            }

            if (repaired == null) {
                val grow = if (fineMask) {
                    (radius / 5).coerceIn(1, 2)
                } else {
                    (radius / 2).coerceIn(MIN_GROW_PX, MAX_GROW_PX)
                }
                val feather = if (fineMask) 2 else FEATHER_PX
                repaired = inpaintBgr(
                    srcBgr,
                    finalMask,
                    radius,
                    growPx = grow,
                    featherPx = feather,
                    protectMask = protectMask,
                    edgeAwareGrow = true,
                )
                usedEngine = "telea"
                changedRoi = computeInpaintRoi(
                    finalMask,
                    srcBgr.cols(),
                    srcBgr.rows(),
                    radius,
                    growPx = grow,
                    featherPx = feather,
                )
            }

            try {
                // 框外像素、保护区像素及原始 Alpha 通道 100% 保留，只写回实际修改过的 ROI
                srcRgba.copyTo(dstRgba)
                if (changedRoi != null) {
                    writeRepairedRoiRgba(srcRgba, repaired, dstRgba, changedRoi)
                    if (protectMask != null) {
                        val srcProt = srcRgba.submat(changedRoi)
                        val dstProt = dstRgba.submat(changedRoi)
                        val maskProt = protectMask.submat(changedRoi)
                        try {
                            srcProt.copyTo(dstProt, maskProt)
                        } finally {
                            srcProt.release()
                            dstProt.release()
                            maskProt.release()
                        }
                    }
                }
            } finally {
                repaired.release()
            }

            val outBitmap = Bitmap.createBitmap(dstRgba.cols(), dstRgba.rows(), Bitmap.Config.ARGB_8888)
            try {
                Utils.matToBitmap(dstRgba, outBitmap)
                val file = File(outputPath)
                file.parentFile?.mkdirs()
                val isJpegOut = isJpegPath(outputPath)
                val format = if (isJpegOut) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG
                val quality = if (isJpegOut) JPEG_QUALITY else 100
                FileOutputStream(file).use { out ->
                    if (!outBitmap.compress(format, quality, out)) {
                        throw IllegalStateException("写文件失败：$outputPath")
                    }
                }
                if (isJpegOut && exifSourcePath != null && File(exifSourcePath).exists()) {
                    copyExif(exifSourcePath, file.absolutePath, dstRgba.cols(), dstRgba.rows())
                }
                val elapsed = SystemClock.elapsedRealtime() - started
                Log.i(
                    TAG,
                    "inpaint ok engine=$usedEngine fine=$fineMask protect=${protectMask != null} " +
                        "${dstRgba.cols()}x${dstRgba.rows()} radius=$radius jpeg=$isJpegOut ${elapsed}ms",
                )
                return mapOf(
                    "outputPath" to file.absolutePath,
                    "width" to dstRgba.cols(),
                    "height" to dstRgba.rows(),
                    "elapsedMs" to elapsed,
                    "maskPixels" to Core.countNonZero(finalMask),
                    "rectPixels" to rectArea,
                    "engine" to usedEngine,
                )
            } finally {
                outBitmap.recycle()
            }
        } finally {
            srcRgba.release()
            maskRgba.release()
            rectMask.release()
            protectRgba?.release()
            protectMask?.release()
            usedMask?.release()
            srcBgr.release()
            dstRgba.release()
            srcBitmap.recycle()
            maskBitmap.recycle()
            protectBitmap?.recycle()
        }
    }

    /** 把 [repairedBgr] 中 [roi] 区域的 RGB 写回 [dstRgba]，同时保留 [srcRgba] 的原始 Alpha 通道。 */
    private fun writeRepairedRoiRgba(
        srcRgba: Mat,
        repairedBgr: Mat,
        dstRgba: Mat,
        roi: Rect,
    ) {
        val srcRoiRgba = srcRgba.submat(roi)
        val dstRoiRgba = dstRgba.submat(roi)
        val repRoiBgr = repairedBgr.submat(roi)
        val repRoiRgba = Mat()
        val mergedRoi = Mat()
        val srcChannels = ArrayList<Mat>(4)
        val repChannels = ArrayList<Mat>(4)
        try {
            Imgproc.cvtColor(repRoiBgr, repRoiRgba, Imgproc.COLOR_BGR2RGBA)
            Core.split(srcRoiRgba, srcChannels)
            Core.split(repRoiRgba, repChannels)
            Core.merge(
                listOf(repChannels[0], repChannels[1], repChannels[2], srcChannels[3]),
                mergedRoi,
            )
            mergedRoi.copyTo(dstRoiRgba)
        } finally {
            srcChannels.forEach { it.release() }
            repChannels.forEach { it.release() }
            mergedRoi.release()
            repRoiRgba.release()
            repRoiBgr.release()
            dstRoiRgba.release()
            srcRoiRgba.release()
        }
    }

    private fun isJpegPath(path: String): Boolean {
        val lower = path.lowercase()
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg")
    }

    /** 将原图的拍摄参数、时间、GPS、色彩空间等 EXIF 元数据复制到输出 JPEG，并重置方向为正常。 */
    private fun copyExif(
        sourcePath: String,
        targetPath: String,
        width: Int,
        height: Int,
    ) {
        try {
            val srcExif = ExifInterface(sourcePath)
            val dstExif = ExifInterface(targetPath)
            for (tag in EXIF_COPY_TAGS) {
                val value = srcExif.getAttribute(tag) ?: continue
                dstExif.setAttribute(tag, value)
            }
            // 像素方向已在 Flutter 解码阶段摆正，必须把 Orientation 重置为 NORMAL，否则相册会二次旋转
            dstExif.setAttribute(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL.toString(),
            )
            dstExif.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, width.toString())
            dstExif.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, height.toString())
            dstExif.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, width.toString())
            dstExif.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, height.toString())
            dstExif.saveAttributes()
        } catch (e: Throwable) {
            Log.w(TAG, "copyExif 失败（保留图片本身）：${e.message}")
        }
    }

    /**
     * 按选区短边自适应收紧掩膜外扩像素，避免小水印被过度膨胀成大片模糊。
     * `requestedGrowPx <= 0` 时返回 0，保持旧调用零外扩语义。
     */
    fun computeAdaptiveGrowPx(mask: Mat, requestedGrowPx: Int): Int {
        val rect = boundingBox(mask) ?: return 0
        return adaptiveGrowFromRect(rect, requestedGrowPx)
    }

    private fun adaptiveGrowFromRect(rect: Rect, requestedGrowPx: Int): Int {
        val clamped = requestedGrowPx.coerceIn(0, 16)
        if (clamped == 0) return 0
        val minSide = minOf(rect.width, rect.height)
        val limit = (minSide * 0.18).toInt().coerceIn(1, 6)
        return minOf(clamped, limit)
    }

    private fun resolveEffectiveFeather(effectiveGrow: Int, featherPx: Int): Int {
        val base = featherPx.coerceIn(0, 16)
        return if (effectiveGrow > 0) maxOf(base, effectiveGrow.coerceIn(2, 5)) else base
    }

    /** 按指定外扩像素计算掩膜外接矩形（夹在图像范围内）。 */
    fun computeRoiWithMargin(
        mask: Mat,
        width: Int,
        height: Int,
        marginPx: Int,
    ): Rect? {
        if (width <= 0 || height <= 0) return null
        val rect = boundingBox(mask) ?: return null
        val margin = marginPx.coerceAtLeast(0)
        val x0 = (rect.x - margin).coerceAtLeast(0)
        val y0 = (rect.y - margin).coerceAtLeast(0)
        val x1 = (rect.x + rect.width + margin).coerceAtMost(width)
        val y1 = (rect.y + rect.height + margin).coerceAtMost(height)
        if (x1 <= x0 || y1 <= y0) return null
        return Rect(x0, y0, x1 - x0, y1 - y0)
    }

    /**
     * 供图片与视频传统路径共用的「实际发生像素修改的 ROI」计算。
     * 包含自适应外扩、边界羽化以及 2px 安全余量，框外像素在修复前后完全一致。
     */
    fun computeInpaintRoi(
        mask: Mat,
        width: Int,
        height: Int,
        radius: Int,
        growPx: Int = 0,
        featherPx: Int = 0,
    ): Rect? {
        if (width <= 0 || height <= 0) return null
        val rect = boundingBox(mask) ?: return null
        val effectiveGrow = adaptiveGrowFromRect(rect, growPx)
        val effectiveFeather = resolveEffectiveFeather(effectiveGrow, featherPx)
        val margin = effectiveGrow + effectiveFeather + 2
        val x0 = (rect.x - margin).coerceAtLeast(0)
        val y0 = (rect.y - margin).coerceAtLeast(0)
        val x1 = (rect.x + rect.width + margin).coerceAtMost(width)
        val y1 = (rect.y + rect.height + margin).coerceAtMost(height)
        if (x1 <= x0 || y1 <= y0) return null
        return Rect(x0, y0, x1 - x0, y1 - y0)
    }

    /**
     * 纯净 OpenCV TELEA 兜底修复（返回新的 8UC3 BGR Mat，调用方负责 release）。
     *
     * 采用边缘阻断自适应外扩与保护区硬锁死羽化融合，避免误吞贴边主体。
     */
    fun inpaintBgr(
        srcBgr: Mat,
        mask: Mat,
        radius: Int,
        growPx: Int = 0,
        featherPx: Int = 0,
        protectMask: Mat? = null,
        edgeAwareGrow: Boolean = false,
    ): Mat {
        require(srcBgr.type() == CvType.CV_8UC3) {
            "inpaintBgr 只接受 8UC3，收到 type=${srcBgr.type()}"
        }
        require(mask.type() == CvType.CV_8UC1) {
            "inpaintBgr 的 mask 只接受 8UC1，收到 type=${mask.type()}"
        }
        require(srcBgr.size() == mask.size()) {
            "BGR ${srcBgr.cols()}x${srcBgr.rows()} 与 Mask " +
                "${mask.cols()}x${mask.rows()} 尺寸不一致"
        }

        val maskRect = boundingBox(mask) ?: return srcBgr.clone()
        val effectiveGrow = adaptiveGrowFromRect(maskRect, growPx)
        val effectiveFeather = resolveEffectiveFeather(effectiveGrow, featherPx)
        val workMask = when {
            effectiveGrow > 0 && edgeAwareGrow ->
                edgeAwareDilateMask(srcBgr, mask, effectiveGrow, protectMask)
            effectiveGrow > 0 -> {
                val dilated = dilateMaskEllipse(mask, effectiveGrow)
                if (protectMask != null) subtractProtectMask(dilated, protectMask)
                dilated
            }
            protectMask != null -> {
                val clipped = mask.clone()
                subtractProtectMask(clipped, protectMask)
                clipped
            }
            else -> mask
        }

        try {
            // ROI 余量要把上下文、外扩与羽化都算进去，否则 Telea 采样或羽化带会被裁掉
            val roi = inpaintRoi(
                workMask,
                srcBgr.cols(),
                srcBgr.rows(),
                radius + effectiveGrow + effectiveFeather,
            ) ?: return srcBgr.clone()

            val out = srcBgr.clone()
            val srcRoi = srcBgr.submat(roi)
            val outRoi = out.submat(roi)
            val maskRoi = workMask.submat(roi)
            val protectRoi = protectMask?.submat(roi)
            val restored = Mat()
            try {
                // inpaint 不保证接受非连续内存（submat 可能就是），clone 一份只有几十 KB
                val srcCopy = srcRoi.clone()
                val maskCopy = maskRoi.clone()
                try {
                    Photo.inpaint(
                        srcCopy,
                        maskCopy,
                        restored,
                        radius.toDouble(),
                        Photo.INPAINT_TELEA,
                    )
                } finally {
                    srcCopy.release()
                    maskCopy.release()
                }
                blendMaskedRegion(
                    src = srcRoi,
                    repaired = restored,
                    mask = maskRoi,
                    dst = outRoi,
                    featherPx = effectiveFeather,
                    protectMask = protectRoi,
                )
            } finally {
                restored.release()
                protectRoi?.release()
                maskRoi.release()
                outRoi.release()
                srcRoi.release()
            }
            return out
        } finally {
            if (workMask !== mask) workMask.release()
        }
    }

    /** 将 [protectMask] 标注的主体像素从 [targetMask] 中扣除。 */
    fun subtractProtectMask(targetMask: Mat, protectMask: Mat) {
        targetMask.setTo(Scalar(0.0), protectMask)
    }

    /** 椭圆结构元做形态学膨胀，让掩膜整体向外吃 `px` 像素。 */
    fun dilateMaskEllipse(mask: Mat, px: Int): Mat {
        val size = (px * 2 + 1).toDouble()
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(size, size))
        val grown = Mat()
        try {
            Imgproc.dilate(mask, grown, kernel)
        } finally {
            kernel.release()
        }
        return grown
    }

    /**
     * 边缘阻断膨胀：
     * - 先用大核中值滤波抹平 2~6px 宽的水印细笔画与浮雕阴影，再在 CIE Lab 空间以「色度梯度为主、
     *   大尺度亮度梯度为辅」识别真正的大色块主体轮廓（如红裙 vs 白裙交界），绝不被浮雕水印自身的
     *   高光/投影边拦死；
     * - 用户绘制的 [protectMask] 始终拥有最高硬阻断优先级。
     */
    fun edgeAwareDilateMask(
        srcBgr: Mat,
        mask: Mat,
        growPx: Int,
        protectMask: Mat? = null,
    ): Mat {
        val steps = growPx.coerceIn(0, 16)
        val result = mask.clone()
        if (protectMask != null) subtractProtectMask(result, protectMask)
        if (steps == 0) return result

        val roi = computeRoiWithMargin(result, srcBgr.cols(), srcBgr.rows(), steps + 16)
            ?: return result

        val srcSub = srcBgr.submat(roi)
        val resSub = result.submat(roi)
        val protSub = protectMask?.submat(roi)

        val smoothBgr = Mat()
        val smoothLab = Mat()
        val labChannels = ArrayList<Mat>(3)
        val gx = Mat()
        val gy = Mat()
        val ax = Mat()
        val ay = Mat()
        val gradL = Mat()
        val gradA = Mat()
        val gradB = Mat()
        val gradChroma = Mat()
        val combined = Mat()
        val barrier = Mat()
        val origKeep = resSub.clone()
        val ring = Mat()
        val kernel3 = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(3.0, 3.0))
        val ringKernel = Imgproc.getStructuringElement(
            Imgproc.MORPH_ELLIPSE,
            Size((steps * 2 + 7).toDouble(), (steps * 2 + 7).toDouble()),
        )
        val next = Mat()
        try {
            // 大核中值滤波抹掉窄水印笔画及浮雕阴影，只留下大面积布料/主体色块轮廓
            Imgproc.medianBlur(srcSub, smoothBgr, 9)
            Imgproc.cvtColor(smoothBgr, smoothLab, Imgproc.COLOR_BGR2Lab)
            Core.split(smoothLab, labChannels)

            fun channelGrad(ch: Mat, dst: Mat) {
                Imgproc.Sobel(ch, gx, CvType.CV_16S, 1, 0, 3)
                Imgproc.Sobel(ch, gy, CvType.CV_16S, 0, 1, 3)
                Core.convertScaleAbs(gx, ax)
                Core.convertScaleAbs(gy, ay)
                Core.addWeighted(ax, 0.5, ay, 0.5, 0.0, dst)
            }

            channelGrad(labChannels[0], gradL)
            channelGrad(labChannels[1], gradA)
            channelGrad(labChannels[2], gradB)
            Core.addWeighted(gradA, 1.2, gradB, 1.2, 0.0, gradChroma)
            Core.addWeighted(gradChroma, 1.0, gradL, 0.35, 0.0, combined)

            Imgproc.dilate(origKeep, ring, ringKernel)
            ring.setTo(Scalar(0.0), origKeep)
            val threshold = if (Core.countNonZero(ring) > 16) {
                val mean = MatOfDouble()
                val std = MatOfDouble()
                try {
                    Core.meanStdDev(combined, mean, std, ring)
                    (mean.toArray()[0] + 1.8 * std.toArray()[0]).coerceIn(52.0, 120.0)
                } finally {
                    mean.release()
                    std.release()
                }
            } else {
                64.0
            }

            Imgproc.threshold(combined, barrier, threshold, 255.0, Imgproc.THRESH_BINARY)
            // 用户明确涂进原始水印区的像素不受自动梯度阻断；保护区始终拥有最高阻断优先级
            barrier.setTo(Scalar(0.0), origKeep)
            if (protSub != null) {
                Core.bitwise_or(barrier, protSub, barrier)
            }

            for (step in 0 until steps) {
                Imgproc.dilate(resSub, next, kernel3)
                next.setTo(Scalar(0.0), barrier)
                next.copyTo(resSub)
            }
            Core.bitwise_or(resSub, origKeep, resSub)
            if (protSub != null) {
                resSub.setTo(Scalar(0.0), protSub)
            }
        } finally {
            next.release()
            ringKernel.release()
            kernel3.release()
            ring.release()
            origKeep.release()
            barrier.release()
            combined.release()
            gradChroma.release()
            gradB.release()
            gradA.release()
            gradL.release()
            ay.release()
            ax.release()
            gy.release()
            gx.release()
            labChannels.forEach { it.release() }
            smoothLab.release()
            smoothBgr.release()
            protSub?.release()
            resSub.release()
            srcSub.release()
        }
        return result
    }

    /**
     * 双极性 + 分色块半透明/3D 浮雕水印剥离引擎（不挖大洞，保住主体布料折角与底层纹理）。
     *
     * 针对实测高难场景（如红白裙摆交界处的 3D 浮雕高光+暗影水印）：
     * 1. 在 CIE Lab 空间用大核中值 + 色彩保边双边滤波构建同色块底色参考场 `refLab`：
     *    中值与双边滤波会彻底抹平 2~8px 宽的亮高光尖峰与暗投影尖峰，但对红白布料交界这类
     *    大面积色块阶跃保持刀切般锐利，绝不把红白交界混成粉红糊块；
     * 2. **双极性逐像素剥离**：同时消除亮于底色的高光笔画（dL > 0）与暗于底色的阴影笔画（dL < 0），
     *    并纠正灰字造成的局部色度褪色（dC）；
     * 3. 干净字缝（|dL| < 6 && dC < 5）100% 保留原图纹理；仅对极少数重度高反差脊线/不透明字迹
     *    做精确笔画级小半径过渡，彻底清净且不损主体。
     */
    fun removeTranslucentWatermark(
        srcBgr: Mat,
        mask: Mat,
        protectMask: Mat? = null,
        growPx: Int = 2,
        radius: Int = 6,
    ): Mat {
        val workMask = edgeAwareDilateMask(srcBgr, mask, growPx.coerceIn(0, 6), protectMask)
        try {
            val roi = computeRoiWithMargin(workMask, srcBgr.cols(), srcBgr.rows(), marginPx = 28)
                ?: return srcBgr.clone()

            val out = srcBgr.clone()
            val srcRoi = srcBgr.submat(roi)
            val outRoi = out.submat(roi)
            val maskRoi = workMask.submat(roi)
            val protRoi = protectMask?.submat(roi)

            val srcCopy = srcRoi.clone()
            val maskCopy = maskRoi.clone()
            val srcLab = Mat()
            val medBgr = Mat()
            val bilat1 = Mat()
            val bilat2 = Mat()
            val refLab = Mat()
            val restoredLab = Mat()
            val restoredBgr = Mat()
            val heavyMask = Mat.zeros(srcCopy.size(), CvType.CV_8UC1)
            val heavyDilated = Mat()
            val dilateKernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(3.0, 3.0))
            try {
                // 步骤 1：大核中值（按修复强度自适应 11..19 奇数核）滤掉 3D 浮雕双极性尖峰，保留大色块阶跃边
                val medK = ((radius * 2 + 1).coerceIn(11, 19)).let { if (it % 2 == 0) it + 1 else it }
                Imgproc.medianBlur(srcCopy, medBgr, medK)
                // 步骤 2：两轮保边双边滤波（sigmaColor=32 严格隔离红白等大色块，同时进一步抹平同色布料内的浮雕残余）
                Imgproc.bilateralFilter(medBgr, bilat1, 13, 32.0, 15.0)
                Imgproc.bilateralFilter(bilat1, bilat2, 13, 28.0, 15.0)

                Imgproc.cvtColor(srcCopy, srcLab, Imgproc.COLOR_BGR2Lab)
                Imgproc.cvtColor(bilat2, refLab, Imgproc.COLOR_BGR2Lab)

                val w = srcCopy.cols()
                val h = srcCopy.rows()
                val total = w * h
                val srcBytes = ByteArray(total * 3)
                val refBytes = ByteArray(total * 3)
                val maskBytes = ByteArray(total)
                srcLab.get(0, 0, srcBytes)
                refLab.get(0, 0, refBytes)
                maskCopy.get(0, 0, maskBytes)

                val outLabBytes = srcBytes.copyOf()
                val heavyBytes = ByteArray(total)
                var heavyCount = 0

                // 步骤 3：逐像素双极性剥离（亮边 + 暗影 + 灰字褪色），干净字缝保持原样
                for (i in 0 until total) {
                    if ((maskBytes[i].toInt() and 0xFF) <= 127) continue
                    val o = i * 3
                    val sL = (srcBytes[o].toInt() and 0xFF).toDouble()
                    val sA = (srcBytes[o + 1].toInt() and 0xFF).toDouble()
                    val sB = (srcBytes[o + 2].toInt() and 0xFF).toDouble()

                    val rL = (refBytes[o].toInt() and 0xFF).toDouble()
                    val rA = (refBytes[o + 1].toInt() and 0xFF).toDouble()
                    val rB = (refBytes[o + 2].toInt() and 0xFF).toDouble()

                    val dL = sL - rL
                    val absDL = kotlin.math.abs(dL)
                    val dA = sA - rA
                    val dB = sB - rB
                    val dC = kotlin.math.hypot(dA, dB)

                    // 干净布料字缝：几乎无偏离参考面，原封不动保留原始布料颗粒与褶皱
                    if (absDL < 6.0 && dC < 5.0) continue

                    // 双极性偏离强度（综合亮度偏离与色度偏离）
                    val lumStrength = ((absDL - 5.0) / 22.0).coerceIn(0.0, 1.0)
                    val chromaStrength = ((dC - 4.0) / 14.0).coerceIn(0.0, 1.0)
                    val blendWeight = maxOf(lumStrength, chromaStrength)

                    // 亮极性 / 暗极性都向同色块平滑参考面拉回，彻底清除浮雕一亮一暗成对压痕
                    // 中等偏离保留 15~30% 原始微弱起伏防塑料感；强偏离（高光/重影/灰字）直接对齐参考底色
                    val pullL = (blendWeight * 1.08).coerceIn(0.0, 1.0)
                    val pullC = maxOf(chromaStrength * 1.12, lumStrength * 0.85).coerceIn(0.0, 1.0)

                    val newL = (sL + (rL - sL) * pullL).coerceIn(0.0, 255.0)
                    val newA = (sA + (rA - sA) * pullC).coerceIn(0.0, 255.0)
                    val newB = (sB + (rB - sB) * pullC).coerceIn(0.0, 255.0)

                    outLabBytes[o] = newL.toInt().toByte()
                    outLabBytes[o + 1] = newA.toInt().toByte()
                    outLabBytes[o + 2] = newB.toInt().toByte()

                    // 标记高反差不透明笔画/浮雕最深脊线，供下方极窄平滑消除残边
                    if (absDL > 30.0 || dC > 18.0) {
                        heavyBytes[i] = 255.toByte()
                        heavyCount++
                    }
                }

                restoredLab.create(srcLab.size(), CvType.CV_8UC3)
                restoredLab.put(0, 0, outLabBytes)
                Imgproc.cvtColor(restoredLab, restoredBgr, Imgproc.COLOR_Lab2BGR)

                // 步骤 4：对高反差浮雕脊线/文字轮廓做极窄 1px 过渡，避免剥离后残留细微亮暗鬼边
                if (heavyCount > 0) {
                    heavyMask.put(0, 0, heavyBytes)
                    Imgproc.dilate(heavyMask, heavyDilated, dilateKernel)
                    if (protRoi != null) {
                        heavyDilated.setTo(Scalar(0.0), protRoi)
                    }
                    if (Core.countNonZero(heavyDilated) > 0) {
                        val refined = Mat()
                        try {
                            // 对已剥离底色后的笔画区再做一次轻量保边双边滤波并只回贴到笔画带，
                            // 既彻底消除细轮廓残影，又严格保持红白大色块边界锐利不串色
                            Imgproc.bilateralFilter(restoredBgr, refined, 9, 26.0, 10.0)
                            refined.copyTo(restoredBgr, heavyDilated)
                        } finally {
                            refined.release()
                        }
                    }
                }

                blendMaskedRegion(
                    src = srcRoi,
                    repaired = restoredBgr,
                    mask = maskRoi,
                    dst = outRoi,
                    featherPx = 2,
                    protectMask = protRoi,
                )
            } finally {
                dilateKernel.release()
                heavyDilated.release()
                heavyMask.release()
                restoredBgr.release()
                restoredLab.release()
                refLab.release()
                bilat2.release()
                bilat1.release()
                medBgr.release()
                srcLab.release()
                maskCopy.release()
                srcCopy.release()
                protRoi?.release()
                maskRoi.release()
                outRoi.release()
                srcRoi.release()
            }
            return out
        } finally {
            workMask.release()
        }
    }

    /**
     * 将 [repaired] 在 [mask] 与 [featherPx] 窄羽化带内融回 [dst]。
     * - [mask] 外保持原样；
     * - [protectMask] 内强制权重为 0.0，100% 保留原始主体像素不串色、不糊边。
     */
    fun blendMaskedRegion(
        src: Mat,
        repaired: Mat,
        mask: Mat,
        dst: Mat,
        featherPx: Int,
        protectMask: Mat? = null,
    ) {
        if (featherPx <= 0) {
            if (protectMask == null) {
                repaired.copyTo(dst, mask)
            } else {
                val effective = mask.clone()
                try {
                    effective.setTo(Scalar(0.0), protectMask)
                    repaired.copyTo(dst, effective)
                } finally {
                    effective.release()
                }
            }
            return
        }
        val alpha = Mat()
        val alpha3 = Mat()
        val srcF = Mat()
        val repF = Mat()
        val delta = Mat()
        val scaled = Mat()
        val blended = Mat()
        try {
            mask.convertTo(alpha, CvType.CV_32F, 1.0 / 255.0)
            val k = (featherPx * 2 + 1).toDouble()
            Imgproc.GaussianBlur(alpha, alpha, Size(k, k), 0.0)
            // 保证水印洞内部严格为 1.0，防止边缘模糊反过来把水印像素带回洞内
            alpha.setTo(Scalar(1.0), mask)
            // 保护区权重强制清零：主体像素 100% 原样保留
            if (protectMask != null) {
                alpha.setTo(Scalar(0.0), protectMask)
            }
            Core.merge(listOf(alpha, alpha, alpha), alpha3)

            src.convertTo(srcF, CvType.CV_32FC3)
            repaired.convertTo(repF, CvType.CV_32FC3)
            Core.subtract(repF, srcF, delta)
            Core.multiply(delta, alpha3, scaled)
            Core.add(srcF, scaled, blended)
            blended.convertTo(dst, CvType.CV_8UC3)
        } finally {
            alpha.release()
            alpha3.release()
            srcF.release()
            repF.release()
            delta.release()
            scaled.release()
            blended.release()
        }
    }

    private fun boundingBox(mask: Mat): Rect? {
        val points = MatOfPoint()
        return try {
            Core.findNonZero(mask, points)
            if (points.empty()) null else Imgproc.boundingRect(points)
        } finally {
            points.release()
        }
    }

    /** 算出实际要做 inpaint 的局部矩形：Mask 外接矩形 + 采样上下文。 */
    private fun inpaintRoi(mask: Mat, width: Int, height: Int, radius: Int): Rect? {
        val rect = boundingBox(mask) ?: return null
        val pad = (radius * 3 + 8).coerceAtLeast(8)
        val x0 = (rect.x - pad).coerceAtLeast(0)
        val y0 = (rect.y - pad).coerceAtLeast(0)
        val x1 = (rect.x + rect.width + pad).coerceAtMost(width)
        val y1 = (rect.y + rect.height + pad).coerceAtMost(height)
        if (x1 <= x0 || y1 <= y0) return null
        return Rect(x0, y0, x1 - x0, y1 - y0)
    }

    /** 把矩形框细分成「像水印的像素」（默认关闭，保留管线实验开关）。 */
    private fun refineMask(srcRgba: Mat, rectMask: Mat): Mat {
        val gray = Mat()
        val gx = Mat()
        val gy = Mat()
        val ax = Mat()
        val ay = Mat()
        val mag = Mat()
        val refined = Mat()
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(3.0, 3.0))
        try {
            Imgproc.cvtColor(srcRgba, gray, Imgproc.COLOR_RGBA2GRAY)

            Imgproc.Sobel(gray, gx, CvType.CV_16S, 1, 0, 3)
            Imgproc.Sobel(gray, gy, CvType.CV_16S, 0, 1, 3)
            Core.convertScaleAbs(gx, ax)
            Core.convertScaleAbs(gy, ay)
            Core.addWeighted(ax, 0.5, ay, 0.5, 0.0, mag)

            val mean = MatOfDouble()
            val std = MatOfDouble()
            Core.meanStdDev(mag, mean, std, rectMask)
            val threshold = (mean.toArray()[0] + 0.8 * std.toArray()[0]).coerceIn(12.0, 200.0)

            Imgproc.threshold(mag, refined, threshold, 255.0, Imgproc.THRESH_BINARY)
            Core.bitwise_and(refined, rectMask, refined)
            Imgproc.dilate(refined, refined, kernel, Point(-1.0, -1.0), 2)
            Core.bitwise_and(refined, rectMask, refined)

            val rectArea = Core.countNonZero(rectMask)
            val refinedArea = Core.countNonZero(refined)
            if (refinedArea < rectArea * MIN_REFINED_RATIO) {
                Log.w(TAG, "refine 结果太小 ($refinedArea/$rectArea)，退回整框")
                return rectMask.clone()
            }
            return refined.clone()
        } finally {
            gray.release()
            gx.release()
            gy.release()
            ax.release()
            ay.release()
            mag.release()
            refined.release()
            kernel.release()
        }
    }
}

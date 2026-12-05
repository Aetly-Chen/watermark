package cn.shuiyin.watermark_remover.media

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 端侧扩展 AI 模型（当前为 LaMa 精细去水印模型）按需下载与本地文件管理器。
 *
 * 设计要点：
 * 1. 下载到 `.tmp` 临时文件，校验最小体积与 ONNX 可解析性后再原子重命名，杜绝半截坏文件污染本地；
 * 2. 内置国内镜像优先 + 官方源自动回退，也允许显式传入自定义下载链接；
 * 3. 删除模型前先通过 [OnnxSessionManager] 释放句柄，避免文件被占用。
 */
object ModelDownloadManager {
    private const val TAG = "WmModelDownload"

    const val MODEL_LAMA = "lama"
    private const val LAMA_RELATIVE_PATH = "models/lama_fp32.onnx"

    /** LaMa 模型约 208 MB（不同导出/量化版本在 40~220 MB 之间，这里按 10 MB 做坏页防线）。 */
    private const val LAMA_MIN_VALID_BYTES = 10L * 1024L * 1024L
    private const val LAMA_ESTIMATED_BYTES = 208_000_000L

    private val LAMA_MIRROR_URLS = listOf(
        "https://hf-mirror.com/Carve/LaMa-ONNX/resolve/main/lama_fp32.onnx",
        "https://huggingface.co/Carve/LaMa-ONNX/resolve/main/lama_fp32.onnx",
    )

    class DownloadCancelledException(message: String = "模型下载已取消") : RuntimeException(message)

    /** 获取模型本地目标文件。 */
    fun modelFile(context: Context, modelId: String): File {
        return when (modelId) {
            MODEL_LAMA -> File(context.filesDir, LAMA_RELATIVE_PATH)
            else -> throw IllegalArgumentException("不支持的模型标识：$modelId")
        }
    }

    /** 检查模型是否已完整落盘。 */
    fun isInstalled(context: Context, modelId: String): Boolean {
        val file = modelFile(context, modelId)
        return file.exists() && file.length() >= minValidBytes(modelId)
    }

    /** 查询指定模型的本地状态（供 Flutter 展示「未下载 / 已就绪」与占用大小）。 */
    fun getStatus(context: Context, modelId: String): Map<String, Any> {
        val file = modelFile(context, modelId)
        val installed = file.exists() && file.length() >= minValidBytes(modelId)
        return mapOf(
            "modelId" to modelId,
            "installed" to installed,
            "sizeBytes" to if (installed) file.length() else 0L,
            "estimatedBytes" to estimatedBytes(modelId),
            "path" to file.absolutePath,
        )
    }

    /** 删除已下载模型并释放对应推理会话。 */
    fun delete(context: Context, modelId: String): Boolean {
        OnnxSessionManager.releaseIfActive(modelId)
        val target = modelFile(context, modelId)
        val tmp = File(target.parentFile, "${target.name}.tmp")
        if (tmp.exists()) tmp.delete()
        return !target.exists() || target.delete()
    }

    /**
     * 执行模型流式下载、校验并原子落盘。
     *
     * @param onProgress 回调 `(downloadedBytes, totalBytes)`，`totalBytes <= 0` 表示服务端未给 Content-Length
     * @param isCancelled 轮询取消标记
     */
    fun download(
        context: Context,
        modelId: String,
        customUrl: String? = null,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): Map<String, Any> {
        val target = modelFile(context, modelId)
        if (target.exists() && target.length() >= minValidBytes(modelId)) {
            return getStatus(context, modelId)
        }

        val candidates = buildList {
            if (!customUrl.isNullOrBlank()) add(customUrl.trim())
            if (modelId == MODEL_LAMA) addAll(LAMA_MIRROR_URLS)
        }
        if (candidates.isEmpty()) {
            throw IllegalArgumentException("没有可用的模型下载地址：$modelId")
        }

        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        var lastError: Throwable? = null

        for (rawUrl in candidates) {
            if (isCancelled()) {
                if (tmp.exists()) tmp.delete()
                throw DownloadCancelledException()
            }
            if (tmp.exists()) tmp.delete()
            try {
                Log.i(TAG, "开始下载模型 model=$modelId url=$rawUrl")
                downloadSingleUrl(rawUrl, tmp, onProgress, isCancelled)

                val downloadedSize = tmp.length()
                val minBytes = minValidBytes(modelId)
                if (downloadedSize < minBytes) {
                    throw IOException(
                        "下载文件不完整（仅 $downloadedSize 字节），可能是网络拦截或镜像异常",
                    )
                }

                // 落盘前用 ONNX Runtime 校验模型头与计算图可读，避免坏文件导致后续推理反复失败
                verifyOnnxFile(tmp)

                OnnxSessionManager.releaseIfActive(modelId)
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    throw IOException("模型文件落盘重命名失败")
                }
                Log.i(TAG, "模型下载并校验完成 model=$modelId bytes=${target.length()}")
                return getStatus(context, modelId)
            } catch (cancelled: DownloadCancelledException) {
                if (tmp.exists()) tmp.delete()
                throw cancelled
            } catch (e: Throwable) {
                Log.w(TAG, "下载源失败 url=$rawUrl reason=${e.message}")
                if (tmp.exists()) tmp.delete()
                lastError = e
            }
        }

        throw IOException(
            "精细模型下载失败，请检查网络后重试（${lastError?.message ?: "连接超时"}）",
            lastError,
        )
    }

    private fun downloadSingleUrl(
        rawUrl: String,
        tmpFile: File,
        onProgress: (Long, Long) -> Unit,
        isCancelled: () -> Boolean,
    ) {
        var currentUrl = rawUrl
        var redirects = 0
        var conn: HttpURLConnection? = null
        try {
            while (true) {
                val next = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 20_000
                    readTimeout = 30_000
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "WatermarkRemover-Android/1.0")
                }
                val code = next.responseCode
                if (code in 301..308) {
                    val location = next.getHeaderField("Location")
                    next.disconnect()
                    if (location.isNullOrBlank() || redirects >= 6) {
                        throw IOException("重定向过多或缺少 Location（HTTP $code）")
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    next.disconnect()
                    throw IOException("服务器返回 HTTP $code")
                }
                conn = next
                break
            }

            val activeConn = conn
            val total = activeConn.contentLengthLong
            var downloaded = 0L
            var lastReportedAt = 0L

            activeConn.inputStream.use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        if (isCancelled()) {
                            throw DownloadCancelledException()
                        }
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read

                        val now = System.currentTimeMillis()
                        if (now - lastReportedAt >= 150L || (total > 0 && downloaded >= total)) {
                            lastReportedAt = now
                            onProgress(downloaded, total)
                        }
                    }
                    output.fd.sync()
                }
            }
            onProgress(downloaded, if (total > 0) total else downloaded)
        } finally {
            conn?.disconnect()
        }
    }

    private fun verifyOnnxFile(file: File) {
        val env = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions()
        var session: OrtSession? = null
        try {
            opts.setCPUArenaAllocator(false)
            opts.setIntraOpNumThreads(1)
            session = env.createSession(file.absolutePath, opts)
            if (session.inputNames.isEmpty() || session.outputNames.isEmpty()) {
                throw IOException("ONNX 模型缺少输入或输出节点")
            }
        } finally {
            session?.close()
            opts.close()
        }
    }

    private fun minValidBytes(modelId: String): Long = when (modelId) {
        MODEL_LAMA -> LAMA_MIN_VALID_BYTES
        else -> 1024L * 1024L
    }

    private fun estimatedBytes(modelId: String): Long = when (modelId) {
        MODEL_LAMA -> LAMA_ESTIMATED_BYTES
        else -> 0L
    }
}

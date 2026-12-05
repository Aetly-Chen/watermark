package cn.shuiyin.watermark_remover.media

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.util.Log

/**
 * 端侧 ONNX 推理会话互斥管理器。
 *
 * 手机端内存受限，同时常驻 MI-GAN 与 LaMa 两个模型会话极易引发 OOM。
 * 本管理器保证同一时刻最多只保活一个 [OrtSession]：切换模型前先释放旧会话，
 * 并统一关闭 CPU Arena 内存池，控制原生堆峰值占用。
 */
object OnnxSessionManager {
    private const val TAG = "WmOnnxSession"

    @Volatile
    private var activeKey: String? = null

    @Volatile
    private var activeSession: OrtSession? = null

    /** 获取或创建指定 [key] 对应的会话；若当前持有的是其他模型会话则先释放。 */
    fun acquire(key: String, modelPath: String): OrtSession {
        synchronized(this) {
            val current = activeSession
            if (current != null && activeKey == key) {
                return current
            }
            releaseLocked()

            val env = OrtEnvironment.getEnvironment()
            val options = OrtSession.SessionOptions()
            try {
                // 手机端关闭 CPU Arena 内存池：压降峰值内存占用，防低内存机型 OOM
                options.setCPUArenaAllocator(false)
                options.setIntraOpNumThreads(
                    Runtime.getRuntime().availableProcessors().coerceIn(2, 4),
                )
                options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                val session = env.createSession(modelPath, options)
                activeKey = key
                activeSession = session
                Log.i(TAG, "ONNX 会话已加载 key=$key path=$modelPath")
                return session
            } finally {
                options.close()
            }
        }
    }

    /** 仅在当前激活会话等于 [key] 时释放，用于删除模型文件前解除句柄占用。 */
    fun releaseIfActive(key: String) {
        synchronized(this) {
            if (activeKey == key) {
                releaseLocked()
            }
        }
    }

    /** 释放当前持有的全部 ONNX 会话。 */
    fun releaseAll() {
        synchronized(this) {
            releaseLocked()
        }
    }

    private fun releaseLocked() {
        val oldKey = activeKey
        val oldSession = activeSession
        activeKey = null
        activeSession = null
        if (oldSession != null) {
            try {
                oldSession.close()
                Log.i(TAG, "ONNX 会话已释放 key=$oldKey")
            } catch (e: Throwable) {
                Log.w(TAG, "释放 ONNX 会话异常 key=$oldKey: ${e.message}")
            }
        }
    }
}

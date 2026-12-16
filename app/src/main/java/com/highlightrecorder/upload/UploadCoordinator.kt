package com.highlightrecorder.upload

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.highlightrecorder.data.FileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * 队列协调的 Android 入口:所有逻辑在 [QueueCoordinator](纯 Kotlin,可用合成仓库与
 * 调度器测试);这里只负责接上进程级依赖、切到 IO 线程并兜住异常。
 */
object UploadCoordinator {

    private const val TAG = "UploadCoordinator"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private const val FOREGROUND_PROBE_INTERVAL_MS = 60_000L

    @Volatile
    private var lastForegroundProbeAt = 0L

    private fun runtime(context: Context): UploadRuntime = AndroidUploadRuntime(context, Deps.get(context))

    /** ClipWriter 写盘成功后调用。上传未启用/未配置时静默跳过,不影响录制。 */
    fun onClipSaved(context: Context, clipUri: Uri, sizeBytes: Long, durationMs: Long) {
        val rt = runtime(context)
        scope.launch {
            runCatching {
                val name = displayName(context, clipUri)
                if (name.isNullOrEmpty()) {
                    rt.log("无法解析文件名,跳过自动上传: $clipUri")
                    return@launch
                }
                QueueCoordinator(rt).onClipSaved(SavedClip(clipUri.toString(), sizeBytes, durationMs))
            }.onFailure { FileLogger.log(TAG, "onClipSaved failed", it) }
        }
    }

    /** App 启动时恢复队列:清理僵死 UPLOADING,认证暂停只走受限探测,其余未完成任务重新入队。 */
    fun reconcile(context: Context) {
        val rt = runtime(context)
        scope.launch {
            runCatching {
                val recovery = QueueCoordinator(rt).reconcile()
                // 启动协调刚探测过时共享给回前台节流,避免 onCreate/onResume 连续重复探测
                if (recovery.probed) lastForegroundProbeAt = rt.now()
            }.onFailure { FileLogger.log(TAG, "reconcile failed", it) }
        }
    }

    /**
     * 配对成功后立即恢复:新凭据刚兑换验证通过,同目标的认证暂停任务当场继续,
     * 不再等下次 App 启动(重新配对是用户当场完成的动作)。
     */
    fun resumeAfterAuthRestored(context: Context) {
        val rt = runtime(context)
        scope.launch {
            runCatching { QueueCoordinator(rt).resumeAfterAuthRestored() }
                .onFailure { FileLogger.log(TAG, "resumeAfterAuthRestored failed", it) }
        }
    }

    /**
     * wifiOnly 切换后按新网络约束对可运行任务重新入队:WorkManager 的 constraint 在
     * 入队时固定(UploadScheduler),DataStore 变更不会传播到已排队的 work。
     */
    fun onWifiOnlyChanged(context: Context, wifiOnly: Boolean) {
        val rt = runtime(context)
        scope.launch {
            runCatching { QueueCoordinator(rt).onWifiOnlyChanged(wifiOnly) }
                .onFailure { FileLogger.log(TAG, "onWifiOnlyChanged failed", it) }
        }
    }

    /** 「保存后自动上传」被重新开启:此前因关闭而停留的自动任务恢复调度。 */
    fun onAutoUploadEnabled(context: Context) {
        val rt = runtime(context)
        scope.launch {
            runCatching { QueueCoordinator(rt).onAutoUploadEnabled() }
                .onFailure { FileLogger.log(TAG, "onAutoUploadEnabled failed", it) }
        }
    }

    /**
     * 回到前台(契约 §6 恢复触发①):有认证暂停的任务时顺带做一次受限探测。
     * 只探测、不上传;同一进程内两次探测至少间隔 [FOREGROUND_PROBE_INTERVAL_MS]。
     */
    fun onForeground(context: Context) {
        val rt = runtime(context)
        scope.launch {
            runCatching {
                val now = rt.now()
                val last = lastForegroundProbeAt
                if (now - last < FOREGROUND_PROBE_INTERVAL_MS) return@launch
                val recovery = QueueCoordinator(rt).recoverAuthByProbe()
                if (recovery.probed) lastForegroundProbeAt = now
            }.onFailure { FileLogger.log(TAG, "onForeground failed", it) }
        }
    }

    /** 用户在队列页手动「重试」一条认证暂停任务:受限鉴权探测通过才恢复,不上传。 */
    suspend fun recoverAuth(context: Context): AuthRecovery =
        QueueCoordinator(runtime(context)).recoverAuthByProbe()

    private fun displayName(context: Context, uri: Uri): String? = runCatching {
        if (uri.scheme == "content") {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.Video.Media.DISPLAY_NAME),
                null, null, null,
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } else {
            uri.path?.let { File(it).name }
        }
    }.getOrNull()
}

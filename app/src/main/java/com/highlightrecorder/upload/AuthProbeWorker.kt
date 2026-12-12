package com.highlightrecorder.upload

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

/**
 * 认证暂停期间的受限鉴权探测(契约 v2.2 §6「AUTH_SUSPECT 恢复触发③队列网络恢复重试」)。
 *
 * 只做 [QueueCoordinator.recoverAuthByProbe]:一次 GET 取证目录列表(1 条),
 * 凭据被接受才把同目标的暂停任务恢复为排队。**这里没有任何上传。**
 * 仍被拒绝或网络不通时按 WorkManager 退避重试,次数有上限;超过上限后只剩
 * App 启动(触发①)与用户在队列页手动重试(触发②)两条恢复路径。
 */
class AuthProbeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext
        val recovery = runCatching {
            QueueCoordinator(AndroidUploadRuntime(app, Deps.get(app))).recoverAuthByProbe()
        }.getOrElse {
            return if (runAttemptCount < MAX_PROBE_ATTEMPTS) Result.retry() else Result.success()
        }
        if (recovery.remaining <= 0) return Result.success()
        return if (runAttemptCount < MAX_PROBE_ATTEMPTS) Result.retry() else Result.success()
    }

    companion object {
        /** 30s 起指数退避(上限 5h)下约 8 天;之后不再后台探测。 */
        const val MAX_PROBE_ATTEMPTS = 40
    }
}

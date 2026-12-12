package com.highlightrecorder.upload

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.highlightrecorder.upload.db.UploadTaskEntity

/**
 * 上传执行器(WorkManager 入口)。全部逻辑在 [UploadTaskRunner]:
 * 读取 Room 任务 → 判定 → Cloudreve 三步协议 → 状态回写。
 *
 * 错误处置遵循对接协议 §7;单并发由 [Deps.uploadMutex] 保证(§7 建议并发 1)。
 * 认证拒绝(401/40020)落为独立的 AUTH_SUSPECT:任务暂停、凭据与原件保留,
 * 不进入 WorkManager 重试;恢复只走受限鉴权探测、重新配对或用户逐项操作。
 */
class UploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext
        val deps = Deps.get(app)
        val id = inputData.getString(KEY_TASK_ID) ?: return Result.failure()
        val outcome = UploadTaskRunner(AndroidUploadRuntime(app, deps)).run(
            taskId = id,
            runAttemptCount = runAttemptCount,
            lock = deps.uploadMutex,
            beforeUpload = { task -> runCatching { setForeground(buildForegroundInfo(task.fileName)) } },
        )
        return when (outcome) {
            RunOutcome.SUCCESS -> Result.success()
            RunOutcome.FAILURE -> Result.failure()
            RunOutcome.RETRY -> Result.retry()
        }
    }

    private fun buildForegroundInfo(fileName: String): ForegroundInfo {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "云端上传", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val notification: Notification = Notification.Builder(applicationContext, CHANNEL_ID)
            .setContentTitle("正在上传取证录像")
            .setContentText(fileName)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .build()
        return if (Build.VERSION.SDK_INT >= 34) {
            ForegroundInfo(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIF_ID, notification)
        }
    }

    companion object {
        const val KEY_TASK_ID = "clientUploadId"
        private const val CHANNEL_ID = "upload"
        private const val NOTIF_ID = 2001
    }
}

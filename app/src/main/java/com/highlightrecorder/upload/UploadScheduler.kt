package com.highlightrecorder.upload

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

/** WorkManager 唯一队列:按任务幂等键命名,重复入队自动去重/替换。 */
object UploadScheduler {

    fun enqueue(context: Context, clientUploadId: String, wifiOnly: Boolean) {
        val request = OneTimeWorkRequestBuilder<UploadWorker>()
            .setInputData(workDataOf(UploadWorker.KEY_TASK_ID to clientUploadId))
            .setConstraints(networkConstraint(wifiOnly))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork("upload_$clientUploadId", ExistingWorkPolicy.REPLACE, request)
    }

    /**
     * 认证暂停后的受限探测(契约 §6 恢复触发③「队列网络恢复重试」)。
     * 它只执行 [AuthProbeWorker]:GET 取证目录列表 1 条,**不上传任何字节**;
     * KEEP 保证不会因反复暂停而重置退避或叠加多个探测。
     */
    fun enqueueAuthProbe(context: Context, wifiOnly: Boolean) {
        val request = OneTimeWorkRequestBuilder<AuthProbeWorker>()
            .setConstraints(networkConstraint(wifiOnly))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(AUTH_PROBE_WORK, ExistingWorkPolicy.KEEP, request)
    }

    private fun networkConstraint(wifiOnly: Boolean): Constraints =
        Constraints.Builder()
            .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .build()

    const val AUTH_PROBE_WORK = "auth_probe"
}

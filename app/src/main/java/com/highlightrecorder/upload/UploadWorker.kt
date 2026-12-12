package com.highlightrecorder.upload

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.highlightrecorder.upload.auth.SodayoDeviceCredentialProvider
import com.highlightrecorder.upload.db.UploadTaskEntity
import com.highlightrecorder.upload.protocol.CloudreveV4Uploader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 上传执行器:读取 Room 任务 → 哈希 → Cloudreve 三步协议 → 状态回写。
 *
 * 错误处置遵循对接协议 §7;单并发由 [Deps.uploadMutex] 保证(§7 建议并发 1)。
 * PAUSE_FOR_REAUTH 返回 failure 结束重试,等用户重新配对(成功回调立即恢复,
 * UploadCoordinator.resumeAfterAuthRestored)、手动重试或下次 App 启动的
 * reconcile 重新入队。
 */
class UploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext
        val deps = Deps.get(app)
        val id = inputData.getString(KEY_TASK_ID) ?: return Result.failure()
        return deps.uploadMutex.withLock {
            // PATCH-APK-03b：持锁后重读任务/settings/配对快照——DONE 检查先于任何
            // 状态写（旧 WorkRequest 不得把 DONE 改回 RETRY_WAIT）；settings 也在锁内读，
            // 与 retarget 同一临界区，避免「读到旧任务再被改投」的覆盖竞态。
            val task = deps.repo.byId(id) ?: return@withLock Result.failure()
            if (task.state == UploadTaskEntity.STATE_DONE) return@withLock Result.success()
            val settings = deps.settingsRepo.snapshot()
            // 自动上传关闭只阻止自动任务；片库显式创建的手动任务照常执行(D-88)。
            if (!settings.canRunTask(task.manual)) {
                deps.repo.markRetryWait(id, runAttemptCount + 1, null, "上传未启用,请到设置页开启")
                return@withLock Result.failure()
            }
            if (runAttemptCount >= ErrorPolicy.MAX_ATTEMPTS) {
                deps.repo.markFailed(id, "重试 ${runAttemptCount} 次后放弃,请手动重试")
                return@withLock Result.failure()
            }
            // 旧 WorkRequest 只允许驱动 QUEUED/RETRY_WAIT；UNRESOLVED/AUTH_SUSPECT/
            // FAILED 必须先经用户逐项动作，不得被历史调度静默重跑。
            if (!isUploadRunnableState(task.state)) {
                return@withLock Result.failure()
            }

            val binding = deps.tokenStore.uploadSnapshot()
            val hasCredentialRecord = deps.tokenStore.hasCredentialRecord()
            // 开发静态令牌路径：仅 DEBUG + 无任何配对记录 + 令牌非空（release 永不旁路）
            val staticFallback = binding == null && !hasCredentialRecord &&
                com.highlightrecorder.BuildConfig.DEBUG && settings.token.isNotBlank()
            val decision = decideUploadTarget(
                binding = binding,
                configuredBase = settings.serverUrl,
                saved = task.savedTarget(),
                staticFallbackAllowed = staticFallback,
                credentialRecordPresent = hasCredentialRecord,
            )

            val base: okhttp3.HttpUrl
            val credentials: CredentialProvider
            val folder: String
            when (decision) {
                is TargetGuardDecision.Block -> {
                    // 目标未验证/已变化/站点不一致：UNRESOLVED + 原件保留 + 零 HTTP
                    deps.repo.markUnresolved(id, decision.reason)
                    return@withLock Result.failure()
                }
                is TargetGuardDecision.AllowBinding -> {
                    base = BaseUrlValidator.validate(decision.binding.target.base) ?: run {
                        deps.repo.markUnresolved(id, "配对绑定的服务器地址无效；原件保留，请重新配对")
                        return@withLock Result.failure()
                    }
                    credentials = decision.binding.credentials()
                    folder = decision.binding.ingestUri
                }
                TargetGuardDecision.AllowStaticDebug -> {
                    base = BaseUrlValidator.validate(settings.serverUrl) ?: run {
                        deps.repo.markFailed(id, "服务器地址无效(仅允许 https 公网地址)")
                        return@withLock Result.failure()
                    }
                    credentials = StaticTokenCredentialProvider(settings.token)
                    folder = settings.targetFolder
                }
            }

            runCatching { setForeground(buildForegroundInfo(task.fileName)) }

            try {
                // 持锁后再标记上传中:等锁的任务保持"排队中"显示,不虚标并发(§7 单并发)
                deps.repo.markUploading(id)
                executeUpload(deps, task, settings, base, credentials, folder)
            } catch (c: CancellationException) {
                // PATCH-02 语义：取消透传（不标重试、不清凭据）；但任务已被 markUploading 置为
                // UPLOADING，若原样透传会卡到进程重启。用 NonCancellable 先恢复 QUEUED
                // （不改 retryCount、不动凭据），再重抛取消。
                withContext(NonCancellable) {
                    runCatching { deps.repo.markQueued(id) }
                }
                throw c
            } catch (e: UploadException) {
                val attempt = runAttemptCount + 1
                when (e.disposition) {
                    RetryDisposition.PERMANENT -> {
                        deps.repo.markFailed(id, diagnose(e))
                        Result.failure()
                    }
                    // 契约 §6:40020/401=撤销/冻结/权限回收(服务端不可区分)——暂停任务+
                    // 【保留 Token】+保留原件;解冻/权限恢复后同 Token 自动恢复。
                    // 仅用户在设置页明确「解除配对」才清除凭据,此处绝不清理。
                    RetryDisposition.AUTH_SUSPECT -> {
                        deps.repo.markRetryWait(
                            id, attempt, null,
                            authSuspectUserMessage(diagnose(e)),
                        )
                        Result.failure()
                    }
                    // 契约 §7:40004 同名冲突/40011 会话无效——弱确认流程,绝不直接判成功
                    RetryDisposition.WEAK_CONFIRM -> {
                        handleWeakConfirm(deps, task, settings, base, credentials, folder, attempt, e)
                    }
                    RetryDisposition.RETRY -> {
                        val delayMs = ErrorPolicy.retryDelayMillis(attempt, e.retryAfterSeconds)
                        deps.repo.markRetryWait(id, attempt, System.currentTimeMillis() + delayMs, diagnose(e))
                        Result.retry()
                    }
                }
            } catch (t: Throwable) {
                // 未预期异常(磁盘/流错误等)按可重试处理,退避后继续
                val attempt = runAttemptCount + 1
                val delayMs = ErrorPolicy.retryDelayMillis(attempt)
                deps.repo.markRetryWait(id, attempt, System.currentTimeMillis() + delayMs, "异常: ${t.message}")
                Result.retry()
            }
        }
    }

    /** correlation_id 已并入 UploadException.message,直接透传。 */
    private fun diagnose(e: UploadException): String = e.message ?: "未知上传错误"

    /**
     * 40004/40011 弱确认(交接 2026-10-22 §C.3):显式 page_size=1000 列表,仅在本任务
     * 目标目录内按精确文件名找候选(冲突按完整 URI 匹配,跨目录不冲突)。
     * - 同名且 size 相符 → 弱确认结案(不构成内容完整性证明,【不删本地原件】);
     * - 同名异物 → 文件名递增 -2/-3(≤3)换 uri 重传;
     * - 无候选且列表可证明完整 → 同 upload_id 重建会话重传(服务端无残留,安全);
     * - 无候选且列表可能截断(达到 page_size 上限) → 确认不充分:保留任务/原件,
     *   不自动重传,等待人工在 UI 重试。
     */
    private suspend fun handleWeakConfirm(
        deps: Dep,
        task: UploadTaskEntity,
        settings: UploadSettings,
        base: okhttp3.HttpUrl,
        credentials: CredentialProvider,
        folder: String,
        attempt: Int,
        cause: UploadException,
    ): Result {
        val id = task.clientUploadId
        // PATCH-APK-03：弱确认与首次上传使用同一份不可变凭据/目录快照，
        // 不再在执行中途从 store 重读（防止分片/确认跨身份混用）。
        val listResult = CloudreveV4Uploader(base, credentials).let { up ->
            runCatching { up.listFiles(folder) }.getOrElse {
                // 列表查询本身失败(网络/鉴权):按可重试退避,不动原件
                val delayMs = ErrorPolicy.retryDelayMillis(attempt)
                deps.repo.markRetryWait(id, attempt, System.currentTimeMillis() + delayMs, "弱确认列表查询失败: ${it.message}")
                return Result.retry()
            }
        }
        val candidate = listResult.files.firstOrNull { it.name == task.fileName }

        return when (WeakConfirm.decide(
            hasCandidate = candidate != null,
            sizeMatches = candidate?.sizeBytes == task.sizeBytes,
            listPossiblyTruncated = listResult.possiblyTruncated,
        )) {
            WeakConfirmDecision.CONFIRMED -> {
                deps.repo.markDone(id, candidate!!.id)
                Result.success()
            }
            WeakConfirmDecision.RENAME_AND_RETRY -> {
                val suffix = maxOf(2, UploadIds.currentSuffix(task.fileName) + 1)
                val newName = UploadIds.fileNameWithSuffix(task.fileName, suffix)
                if (newName == null) {
                    deps.repo.markFailed(id, "同名异物且重命名次数用尽(>3),请手动处理: ${task.fileName}")
                    Result.failure()
                } else {
                    val newId = "$id-$suffix"
                    deps.repo.renameIdentity(id, newId, newName)
                    UploadScheduler.enqueue(applicationContext, newId, settings.wifiOnly)
                    Result.success()
                }
            }
            WeakConfirmDecision.SAFE_REUPLOAD -> {
                val delayMs = ErrorPolicy.retryDelayMillis(attempt)
                deps.repo.markRetryWait(id, attempt, System.currentTimeMillis() + delayMs, "弱确认未过(列表完整无同名文件),同 upload_id 重建会话重传")
                Result.retry()
            }
            WeakConfirmDecision.INSUFFICIENT_LIST -> {
                deps.repo.markUnresolved(
                    id,
                    "确认不充分:目录文件数达列表上限(${listResult.requestedPageSize}),无法证明目标文件不存在;任务与原件已保留,请人工核实后重试。原因: ${diagnose(cause)}",
                )
                Result.failure() // 不自动重传
            }
        }
    }

    private suspend fun executeUpload(
        deps: Dep,
        task: UploadTaskEntity,
        settings: UploadSettings,
        base: okhttp3.HttpUrl,
        credentials: CredentialProvider,
        folder: String,
    ): Result {
        val id = task.clientUploadId
        val source = ClipChunkSource(applicationContext.contentResolver, Uri.parse(task.contentUri), task.sizeBytes)

        var current = task
        if (current.sha256 == null) {
            val sha = withContext(Dispatchers.IO) { sha256Of(source, current.sizeBytes) }
            current = deps.repo.setSha256(id, sha) ?: return Result.failure()
        }

        // PATCH-APK-03：凭据/目录来自本次执行期不可变快照（配对或 DEBUG 静态回退），
        // 上传、弱确认、resolveFileId 全部使用同一 base+credentials+folder。
        val uploader = CloudreveV4Uploader(base, credentials)
        val fileId = uploader.upload(
            fileName = current.fileName,
            mimeType = current.mimeType,
            sizeBytes = current.sizeBytes,
            sha256 = current.sha256,
            clientUploadId = current.clientUploadId,
            targetFolder = folder,
            source = source,
            lastModifiedMs = current.recordedAt,
            onProgress = { bytes, parts, total ->
                deps.repo.updateProgress(id, bytes, parts, total)
            },
        )
        // hash_id 解析:上传本身不返回 file_id,按文件名从取证目录列表获取(契约 §4.3)
        val serverFileId = runCatching {
            uploader.resolveFileId(folder, current.fileName)
        }.getOrNull()
        deps.repo.markDone(id, serverFileId ?: fileId)
        // 仅直接成功(未走弱确认)且用户显式开启时才删本地;弱确认路径永不删除(契约 §7/E3)
        if (settings.deleteAfterUpload) {
            runCatching {
                applicationContext.contentResolver.delete(Uri.parse(current.contentUri), null, null)
            }
        }
        return Result.success()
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

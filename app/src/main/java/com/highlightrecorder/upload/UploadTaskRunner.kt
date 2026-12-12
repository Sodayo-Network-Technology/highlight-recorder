package com.highlightrecorder.upload

import com.highlightrecorder.upload.db.UploadTaskEntity
import com.highlightrecorder.upload.protocol.CloudreveV4Uploader
import com.highlightrecorder.upload.protocol.WEAK_CONFIRM_PAGE_SIZE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

/** 单次执行的结果,与 WorkManager 的 Result 一一对应(见 UploadWorker)。 */
enum class RunOutcome { SUCCESS, FAILURE, RETRY }

/**
 * 执行一条上传任务:读任务 → 判定是否允许 → 目标守卫 → 协议上传 → 状态回写。
 *
 * 只依赖 [UploadRuntime],不含 Android 类型;生产由 [UploadWorker] 调用,
 * 测试用合成仓库/调度器/协议客户端驱动同一段代码并统计实际上传次数。
 */
class UploadTaskRunner(private val rt: UploadRuntime) {

    suspend fun run(
        taskId: String,
        runAttemptCount: Int,
        lock: Mutex? = null,
        beforeUpload: suspend (UploadTaskEntity) -> Unit = {},
    ): RunOutcome {
        suspend fun body(): RunOutcome {
            // 持锁后重读任务/settings/配对快照——DONE 检查先于任何状态写(旧 WorkRequest
            // 不得把 DONE 改回 RETRY_WAIT);与改投同一临界区,避免读到旧任务再被改投。
            val task = rt.repo.byId(taskId) ?: return RunOutcome.FAILURE
            if (task.state == UploadTaskEntity.STATE_DONE) return RunOutcome.SUCCESS
            val settings = rt.settings()
            if (!settings.canRunTask(task.manual)) {
                // 自动上传关闭:任务原样留在队列,不算一次尝试、不写错误
                rt.repo.markAutoUploadOff(taskId)
                return RunOutcome.FAILURE
            }
            rt.repo.clearAutoUploadHold(taskId)
            if (runAttemptCount >= ErrorPolicy.MAX_ATTEMPTS) {
                rt.repo.markFailed(taskId, "重试 ${runAttemptCount} 次后放弃,请手动重试")
                return RunOutcome.FAILURE
            }
            // 旧 WorkRequest 只允许驱动 QUEUED/RETRY_WAIT;UNRESOLVED/AUTH_SUSPECT/
            // FAILED 必须先经用户逐项动作,不得被历史调度静默重跑。
            if (!isUploadRunnableState(task.state)) return RunOutcome.FAILURE

            val binding = rt.binding()
            val hasCredentialRecord = rt.hasCredentialRecord()
            // 开发静态令牌路径:仅 DEBUG + 无任何配对记录 + 令牌非空(release 永不旁路)
            val staticFallback = binding == null && !hasCredentialRecord && rt.isDebugBuild && settings.token.isNotBlank()
            val decision = decideUploadTarget(
                binding = binding,
                configuredBase = settings.serverUrl,
                saved = task.savedTarget(),
                staticFallbackAllowed = staticFallback,
                credentialRecordPresent = hasCredentialRecord,
            )

            val base: HttpUrl
            val credentials: CredentialProvider
            val folder: String
            when (decision) {
                is TargetGuardDecision.Block -> {
                    // 目标未验证/已变化/站点不一致:UNRESOLVED + 原件保留 + 零 HTTP
                    rt.repo.markUnresolved(taskId, decision.reason, UploadTaskEntity.HOLD_TARGET_UNCLEAR)
                    return RunOutcome.FAILURE
                }
                is TargetGuardDecision.AllowBinding -> {
                    base = BaseUrlValidator.validate(decision.binding.target.base) ?: run {
                        rt.repo.markUnresolved(taskId, "配对绑定的服务器地址无效；原件保留，请重新配对", UploadTaskEntity.HOLD_TARGET_UNCLEAR)
                        return RunOutcome.FAILURE
                    }
                    credentials = decision.binding.credentials()
                    folder = decision.binding.ingestUri
                }
                TargetGuardDecision.AllowStaticDebug -> {
                    base = BaseUrlValidator.validate(settings.serverUrl) ?: run {
                        rt.repo.markFailed(taskId, "服务器地址无效(仅允许 https 公网地址)")
                        return RunOutcome.FAILURE
                    }
                    credentials = StaticTokenCredentialProvider(settings.token)
                    folder = settings.targetFolder
                }
            }

            beforeUpload(task)

            try {
                // 持锁后再标记上传中:等锁的任务保持"排队中"显示,不虚标并发(§7 单并发)
                rt.repo.markUploading(taskId)
                executeUpload(task, settings, base, credentials, folder)
            } catch (c: CancellationException) {
                // 取消透传(不标重试、不清凭据);但任务已被 markUploading 置为 UPLOADING,
                // 若原样透传会卡到进程重启。先恢复 QUEUED(不改 retryCount、不动凭据),再重抛。
                withContext(NonCancellable) {
                    runCatching { rt.repo.markQueued(taskId) }
                }
                throw c
            } catch (e: UploadException) {
                val attempt = runAttemptCount + 1
                return when (e.disposition) {
                    RetryDisposition.PERMANENT -> {
                        rt.repo.markFailed(taskId, diagnose(e))
                        RunOutcome.FAILURE
                    }
                    // 契约 §6:40020/401=撤销/冻结/权限回收(服务端不可区分)——暂停任务+
                    // 【保留 Token】+保留原件;解冻/权限恢复后同 Token 自动恢复。
                    // 仅用户在设置页明确「解除配对」才清除凭据,此处绝不清理。
                    RetryDisposition.AUTH_SUSPECT -> {
                        // 独立的暂停状态(不是网络退避):重启/换网都不会重新上传。
                        rt.repo.markAuthSuspect(taskId, attempt, authSuspectUserMessage(diagnose(e)))
                        // 之后只做受限探测,凭据被接受才恢复
                        rt.scheduler.scheduleAuthProbe(settings.wifiOnly)
                        RunOutcome.FAILURE
                    }
                    // 契约 §7:40004 同名冲突/40011 会话无效——弱确认流程,绝不直接判成功
                    RetryDisposition.WEAK_CONFIRM ->
                        handleWeakConfirm(task, settings, base, credentials, folder, attempt, e)
                    RetryDisposition.RETRY -> {
                        val delayMs = ErrorPolicy.retryDelayMillis(attempt, e.retryAfterSeconds)
                        rt.repo.markRetryWait(taskId, attempt, rt.now() + delayMs, diagnose(e))
                        RunOutcome.RETRY
                    }
                }
            } catch (t: Throwable) {
                // 未预期异常(磁盘/流错误等)按可重试处理,退避后继续
                val attempt = runAttemptCount + 1
                val delayMs = ErrorPolicy.retryDelayMillis(attempt)
                rt.repo.markRetryWait(taskId, attempt, rt.now() + delayMs, "异常: ${t.message}")
                return RunOutcome.RETRY
            }
            return RunOutcome.SUCCESS
        }
        return if (lock != null) lock.withLock { body() } else body()
    }

    /** correlation_id 已并入 UploadException.message,直接透传。 */
    private fun diagnose(e: UploadException): String = e.message ?: "未知上传错误"

    /**
     * 40004/40011 弱确认(交接 2026-10-22 §C.3):显式 page_size=1000 列表,仅在本任务
     * 目标目录内按精确文件名找候选(冲突按完整 URI 匹配,跨目录不冲突)。
     */
    private suspend fun handleWeakConfirm(
        task: UploadTaskEntity,
        settings: UploadSettings,
        base: HttpUrl,
        credentials: CredentialProvider,
        folder: String,
        attempt: Int,
        cause: UploadException,
    ): RunOutcome {
        val taskId = task.clientUploadId
        // 弱确认与首次上传使用同一份不可变凭据/目录快照,不在执行中途重读
        val listResult = try {
            rt.client(base, credentials).listFiles(folder, WEAK_CONFIRM_PAGE_SIZE)
        } catch (t: Throwable) {
            // 列表查询本身失败(网络/鉴权):按可重试退避,不动原件
            val delayMs = ErrorPolicy.retryDelayMillis(attempt)
            rt.repo.markRetryWait(taskId, attempt, rt.now() + delayMs, "弱确认列表查询失败: ${t.message}")
            return RunOutcome.RETRY
        }
        val candidate = listResult.files.firstOrNull { it.name == task.fileName }

        return when (
            WeakConfirm.decide(
                hasCandidate = candidate != null,
                sizeMatches = candidate?.sizeBytes == task.sizeBytes,
                listPossiblyTruncated = listResult.possiblyTruncated,
            )
        ) {
            WeakConfirmDecision.CONFIRMED -> {
                rt.repo.markDone(taskId, candidate!!.id)
                RunOutcome.SUCCESS
            }
            WeakConfirmDecision.RENAME_AND_RETRY -> {
                val suffix = maxOf(2, UploadIds.currentSuffix(task.fileName) + 1)
                val newName = UploadIds.fileNameWithSuffix(task.fileName, suffix)
                if (newName == null) {
                    rt.repo.markFailed(taskId, "同名异物且重命名次数用尽(>3),请手动处理: ${task.fileName}")
                    RunOutcome.FAILURE
                } else {
                    val newId = "$taskId-$suffix"
                    rt.repo.renameIdentity(taskId, newId, newName)
                    rt.scheduler.enqueue(newId, settings.wifiOnly)
                    RunOutcome.SUCCESS
                }
            }
            WeakConfirmDecision.SAFE_REUPLOAD -> {
                val delayMs = ErrorPolicy.retryDelayMillis(attempt)
                rt.repo.markRetryWait(taskId, attempt, rt.now() + delayMs, "弱确认未过(列表完整无同名文件),同 upload_id 重建会话重传")
                RunOutcome.RETRY
            }
            WeakConfirmDecision.INSUFFICIENT_LIST -> {
                rt.repo.markUnresolved(
                    taskId,
                    "确认不充分:目录文件数达列表上限(${listResult.requestedPageSize}),无法证明目标文件不存在;任务与原件已保留,请人工核实后重试。原因: ${diagnose(cause)}",
                    UploadTaskEntity.HOLD_RESULT_UNKNOWN,
                )
                RunOutcome.FAILURE // 不自动重传
            }
        }
    }

    private suspend fun executeUpload(
        task: UploadTaskEntity,
        settings: UploadSettings,
        base: HttpUrl,
        credentials: CredentialProvider,
        folder: String,
    ) {
        val taskId = task.clientUploadId
        val source = rt.openSource(task.contentUri, task.sizeBytes)

        var current = task
        if (current.sha256 == null) {
            val sha = withContext(Dispatchers.IO) { sha256Of(source, current.sizeBytes) }
            current = rt.repo.setSha256(taskId, sha) ?: throw CancellationException("task disappeared")
        }

        // 凭据/目录来自本次执行期不可变快照(配对或 DEBUG 静态回退),
        // 上传、弱确认、resolveFileId 全部使用同一 base+credentials+folder。
        val uploader = rt.client(base, credentials)
        val fileId = uploader.upload(
            fileName = current.fileName,
            mimeType = current.mimeType,
            sizeBytes = current.sizeBytes,
            sha256 = current.sha256,
            clientUploadId = current.clientUploadId,
            targetFolder = folder,
            source = source,
            lastModifiedMs = current.recordedAt,
            onProgress = { bytes, parts, total -> rt.repo.updateProgress(taskId, bytes, parts, total) },
        )
        // hash_id 解析:上传本身不返回 file_id,按文件名从取证目录列表获取(契约 §4.3)
        val serverFileId = runCatching { uploader.resolveFileId(folder, current.fileName) }.getOrNull()
        rt.repo.markDone(taskId, serverFileId ?: fileId)
        // D-96：删除原件必须同时满足「这条任务入队时用户明确确认过删除」与
        // 「全局开关此刻仍开着」。只在直接成功路径执行；弱确认路径永不删除（契约 §7/E3）。
        // 历史任务（列为 null）与确认时保留的任务一律保留原件。
        if (current.willDeleteOriginal(settings.deleteAfterUpload)) {
            runCatching { rt.deleteOriginal(current.contentUri) }
                .onFailure { rt.log("原件删除失败，已保留: ${it.message}") }
        }
    }
}

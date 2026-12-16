package com.highlightrecorder.upload

import com.highlightrecorder.upload.db.UploadTaskEntity
import kotlinx.coroutines.CancellationException
import java.util.UUID

/** 受限鉴权探测的结果。探测只发一次「取证目录列表 1 条」,不上传任何字节。 */
enum class AuthProbeOutcome {
    /** 凭据再次被接受:可以恢复同目标的暂停任务。 */
    ACCEPTED,

    /** 仍被拒绝(401/40020):任务保持认证暂停。 */
    REJECTED_AUTH,

    /** 未配对。 */
    NO_BINDING,

    /** 有配对记录但缺可信目标或地址无效:无法探测。 */
    TARGET_INVALID,

    /** 网络错误/5xx:无法得出结论,任务保持暂停。 */
    NETWORK_ERROR,

    /** 其他拒绝(如未知 403):不下结论,任务保持暂停。 */
    REJECTED_OTHER,
}

data class AuthRecovery(
    /** 是否真的发出了探测请求。 */
    val probed: Boolean,
    val outcome: AuthProbeOutcome?,
    /** 本次恢复为排队并重新入队的任务数。 */
    val released: Int,
    /** 仍处于认证暂停的任务数。 */
    val remaining: Int,
    /** 本次恢复并已入队的任务 id(重排其余任务时跳过)。 */
    val releasedIds: Set<String> = emptySet(),
)

/**
 * 队列协调:重启恢复、重新配对、网络约束变化、自动上传开关、认证暂停的恢复。
 *
 * 只依赖 [UploadRuntime],不含 Android 类型。关键不变量:
 *  - 只有 QUEUED / 到期重试的 RETRY_WAIT 会被重新入队;
 *  - AUTH_SUSPECT(及历史数据里无法区分的「暂停且无重试时刻」)不会被重启、换网、
 *    Wi-Fi 切换当成普通离线任务重新上传;它只通过受限鉴权探测、重新配对或用户
 *    逐项操作恢复;
 *  - 探测与上传分开计数:探测=GET 列表 1 条,恢复后由 Worker 才真正上传。
 */
class QueueCoordinator(private val rt: UploadRuntime) {

    suspend fun probeAuth(): AuthProbeOutcome {
        val binding = rt.binding()
        if (binding == null || !binding.usable()) {
            return if (rt.hasCredentialRecord()) AuthProbeOutcome.TARGET_INVALID else AuthProbeOutcome.NO_BINDING
        }
        val base = BaseUrlValidator.validate(binding.target.base) ?: return AuthProbeOutcome.TARGET_INVALID
        return try {
            rt.client(base, binding.credentials()).listFiles(binding.ingestUri, AUTH_PROBE_PAGE_SIZE)
            AuthProbeOutcome.ACCEPTED
        } catch (c: CancellationException) {
            throw c
        } catch (e: UploadException) {
            when (e.disposition) {
                RetryDisposition.AUTH_SUSPECT -> AuthProbeOutcome.REJECTED_AUTH
                RetryDisposition.RETRY, RetryDisposition.WEAK_CONFIRM -> AuthProbeOutcome.NETWORK_ERROR
                RetryDisposition.PERMANENT -> AuthProbeOutcome.REJECTED_OTHER
            }
        } catch (t: Throwable) {
            AuthProbeOutcome.NETWORK_ERROR
        }
    }

    private fun matchesCurrentTarget(task: UploadTaskEntity, binding: PairedUploadSnapshot?): Boolean {
        val saved = task.savedTarget() ?: return false
        return binding != null && saved.matches(binding.target)
    }

    /**
     * 认证暂停的任务中,目标等于当前绑定目标的那些 → QUEUED 并重新入队。其他不动。
     * 返回本次恢复的任务 id(调用方重排队列时跳过它们,一条任务只排一次队)。
     */
    private suspend fun releasePausedForCurrentTarget(): List<String> {
        val binding = rt.binding() ?: return emptyList()
        val wifiOnly = rt.settings().wifiOnly
        val released = ArrayList<String>()
        rt.repo.byStates(listOf(UploadTaskEntity.STATE_AUTH_SUSPECT)).forEach { task ->
            if (!matchesCurrentTarget(task, binding)) return@forEach
            if (rt.repo.releaseAuthSuspect(task.clientUploadId) != null) {
                rt.scheduler.enqueue(task.clientUploadId, wifiOnly)
                released += task.clientUploadId
            }
        }
        return released
    }

    /**
     * D-122：把旧版本遗留的孤儿暂停行(RETRY_WAIT + nextRetryAt=null + hold=null)归一化，
     * 让启动协调、回前台与显式重试共用同一判定/归一化：
     *  - 自动上传关闭时，自动任务只标 AUTO_UPLOAD_OFF(不探测、不发送)；
     *  - 其余行落为显式认证暂停(AUTH_SUSPECT + HOLD_AUTH_SUSPECT)，保留重试计数、
     *    错误文本与目标快照，随后由同一受限探测决定是否恢复。
     */
    private suspend fun normalizeLegacyPausedRows() {
        val legacy = rt.repo.pending().filter { isLegacyPausedRow(it) }
        if (legacy.isEmpty()) return
        normalizeLegacyRows(legacy, autoUploadOn = rt.settings().enabled)
    }

    private suspend fun normalizeLegacyRows(tasks: List<UploadTaskEntity>, autoUploadOn: Boolean) {
        tasks.forEach { task ->
            if (!task.manual && !autoUploadOn) {
                rt.repo.markAutoUploadOff(task.clientUploadId)
            } else {
                rt.repo.markAuthSuspect(task.clientUploadId, task.retryCount, task.lastError)
            }
        }
    }

    /**
     * 受限鉴权探测后恢复:只有凭据被接受才恢复同目标的暂停任务。
     * 被拒绝/网络错误/无结论时任务保持暂停,且不发起任何上传。
     * 旧版孤儿暂停行先归一化为 AUTH_SUSPECT，与回前台/显式重试走同一路径。
     */
    suspend fun recoverAuthByProbe(): AuthRecovery {
        normalizeLegacyPausedRows()
        val paused = rt.repo.byStates(listOf(UploadTaskEntity.STATE_AUTH_SUSPECT))
        if (paused.isEmpty()) return AuthRecovery(probed = false, outcome = null, released = 0, remaining = 0)
        val outcome = probeAuth()
        if (outcome != AuthProbeOutcome.ACCEPTED) {
            return AuthRecovery(probed = true, outcome = outcome, released = 0, remaining = paused.size)
        }
        val released = releasePausedForCurrentTarget()
        return AuthRecovery(
            probed = true,
            outcome = outcome,
            released = released.size,
            remaining = paused.size - released.size,
            releasedIds = released.toSet(),
        )
    }

    /** App 启动:清理僵死 UPLOADING → 认证暂停的只走受限探测 → 其余未完成任务重新入队。 */
    suspend fun reconcile(): AuthRecovery {
        rt.repo.resetStuck()
        val recovery = recoverAuthByProbe()
        enqueuePending(skip = recovery.releasedIds)
        return recovery
    }

    /**
     * 重新配对成功:新凭据刚被兑换验证,直接恢复同目标的暂停任务,再重排其余任务。
     * 返回恢复的任务数。
     */
    suspend fun resumeAfterAuthRestored(): Int {
        val released = releasePausedForCurrentTarget()
        enqueuePending(skip = released.toSet())
        return released.size
    }

    /** Wi-Fi 约束变化:按新约束重排可运行任务。 */
    suspend fun onWifiOnlyChanged(wifiOnly: Boolean) = enqueuePending(wifiOnly = wifiOnly)

    /** 自动上传被重新开启:自动任务恢复调度。 */
    suspend fun onAutoUploadEnabled() = enqueuePending()

    private suspend fun enqueuePending(wifiOnly: Boolean? = null, skip: Set<String> = emptySet()) {
        val settings = rt.settings()
        val paired = rt.binding() != null
        val auto = settings.canAutoQueue(paired)
        val pending = rt.repo.pending()
        val runnable = ArrayList<UploadTaskEntity>()
        val legacyPaused = ArrayList<UploadTaskEntity>()
        pending.forEach { task ->
            // 历史数据(D-89 之前):认证暂停与「上传未启用」都是 RETRY_WAIT 且无重试时刻,
            // 不能当普通离线任务重传——单独处理
            if (isLegacyPausedRow(task)) legacyPaused.add(task) else runnable.add(task)
        }
        val constraint = wifiOnly ?: settings.wifiOnly
        runnable.forEach { task ->
            // 自动上传关闭时,用户显式创建的手动任务仍须恢复;本次已入队的不重复入队
            if ((auto || task.manual) && task.clientUploadId !in skip) {
                rt.scheduler.enqueue(task.clientUploadId, constraint)
            }
        }
        if (legacyPaused.isEmpty()) return
        resolveLegacyPaused(legacyPaused, autoUploadOn = settings.enabled, wifiOnly = constraint, skip = skip)
    }

    private suspend fun resolveLegacyPaused(
        tasks: List<UploadTaskEntity>,
        autoUploadOn: Boolean,
        wifiOnly: Boolean,
        skip: Set<String>,
    ) {
        val toResolve = tasks.filter { it.manual || autoUploadOn }
        // 与 recoverAuthByProbe 共用归一化:自动上传关闭的自动任务 → AUTO_UPLOAD_OFF,
        // 其余 → 显式认证暂停(AUTH_SUSPECT + HOLD_AUTH_SUSPECT)
        normalizeLegacyRows(tasks, autoUploadOn)
        if (toResolve.isEmpty()) return
        when (probeAuth()) {
            AuthProbeOutcome.ACCEPTED -> {
                val binding = rt.binding()
                toResolve.forEach { task ->
                    if (matchesCurrentTarget(task, binding) && task.clientUploadId !in skip) {
                        if (rt.repo.releaseAuthSuspect(task.clientUploadId) != null) {
                            rt.scheduler.enqueue(task.clientUploadId, wifiOnly)
                        }
                    }
                }
            }
            // 已归一化为 AUTH_SUSPECT:凭据仍被拒/无法使用/无结论时保持暂停,不重传
            AuthProbeOutcome.REJECTED_AUTH, AuthProbeOutcome.TARGET_INVALID,
            AuthProbeOutcome.NO_BINDING, AuthProbeOutcome.NETWORK_ERROR, AuthProbeOutcome.REJECTED_OTHER -> Unit
        }
    }

    /**
     * 保存成功 → 任务入库 → 入队(顺序固定:持久化先于调度)。
     * 自动路径:仅「保存后自动上传」开启时才建任务;原片时间=保存回调时刻。
     */
    suspend fun onClipSaved(clip: SavedClip) {
        val settings = rt.settings()
        if (!settings.enabled) return
        // 入库前先取一次不可变配对快照;任务目标与 upload_id 的 deviceId 都来自同一快照
        val binding = rt.binding()
        val paired = binding != null
        // 开发静态令牌回退:仅 DEBUG + 未配对(release 不放行)
        val hasCredentialRecord = rt.hasCredentialRecord()
        val staticFallback = !paired && !hasCredentialRecord && rt.isDebugBuild && settings.token.isNotBlank()
        val trusted = paired || (staticFallback && settings.serverUrlValid)
        if (paired && !settings.serverUrlValid) {
            rt.log("配对绑定的服务器地址无效,跳过自动上传")
            return
        }
        val now = rt.now()
        // upload_id 确定性生成:UUIDv5(设备ID+SHA256+采集日期),同任务重试必须复用
        val sha = runCatching { sha256Of(rt.openSource(clip.contentUri, clip.sizeBytes), clip.sizeBytes) }.getOrNull()
        val uploadId = if (sha != null && binding != null) {
            UploadIds.stableUploadId(binding.deviceId, sha, now)
        } else if (sha != null) {
            UploadIds.stableUploadId(rt.deviceId(), sha, now)
        } else {
            UUID.randomUUID().toString() // 哈希失败兜底:随机 id,执行时补算 sha256
        }
        val entity = UploadTaskEntity(
            clientUploadId = uploadId,
            contentUri = clip.contentUri,
            // 上传文件名含 upload_id 短码(唯一性由 upload_id 保证)
            fileName = "replay-" + UploadIds.fileStamp(now) + "-" + uploadId.substring(0, 8) + ".mp4",
            mimeType = "video/mp4",
            sizeBytes = clip.sizeBytes,
            sha256 = sha,
            recordedAt = now,
            durationMs = clip.durationMs,
            // 入队时刻的服务端可信目标快照(legacy/静态回退=null)
            targetBase = binding?.target?.base,
            targetId = binding?.target?.id,
            targetLabel = binding?.target?.label,
            state = if (trusted) UploadTaskEntity.STATE_QUEUED else UploadTaskEntity.STATE_UNRESOLVED,
            lastError = if (trusted) null else {
                "上传目标未验证（未配对或旧配对缺少服务端目标身份）；原片已保存，请重新配对后在队列逐项确认"
            },
            hold = if (trusted) null else UploadTaskEntity.HOLD_TARGET_UNCLEAR,
            createdAt = now,
            updatedAt = now,
            recordedAtSource = UploadTaskEntity.RECORDED_FROM_SAVE_EVENT,
            // D-96：原件去向在入队时按当时的开关固定；之后开关怎么变都不改这条任务
            deleteOriginalOnSuccess = settings.deleteAfterUpload,
        )
        // 1. 先入库;同 id 已存在则不覆盖既有任务
        val inserted = rt.repo.insertIfAbsent(entity)
        if (inserted && trusted) {
            rt.scheduler.enqueue(entity.clientUploadId, settings.wifiOnly) // 2. 后入队
        }
    }

    companion object {
        /** 受限鉴权探测只取 1 条目录项。 */
        const val AUTH_PROBE_PAGE_SIZE = 1
    }
}

/** 保存回调交给协调器的最小信息(名字由调用方解析;解析不到名字则不建任务)。 */
data class SavedClip(
    val contentUri: String,
    val sizeBytes: Long,
    val durationMs: Long,
)

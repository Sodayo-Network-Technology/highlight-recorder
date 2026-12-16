package com.highlightrecorder.upload

import com.highlightrecorder.upload.db.UploadTaskEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 片库「手动上传」需要的外部能力。生产实现是 [AndroidUploadRuntime];
 * 测试用合成实现驱动同一段入队代码并统计入库行与排队次数。
 */
interface ManualRuntime {
    val repo: UploadTaskRepository
    val scheduler: UploadSchedulerPort

    /** 当前配对快照(未配对/旧配对缺身份 = null)。 */
    fun binding(): PairedUploadSnapshot?

    fun hasCredentialRecord(): Boolean

    suspend fun settings(): UploadSettings

    fun now(): Long

    /** 在入队临界区**之外**调用:流式计算原片摘要;读不到返回 null。 */
    suspend fun sha256Of(contentUri: String, sizeBytes: Long): String?

    /** 入队临界区:与上传执行共用,保证「查重+插入」不会和执行中的任务交错。 */
    val enqueueLock: Mutex

    /** 诊断日志(不含令牌、配对码)。默认不记录。 */
    fun log(message: String) {}
}

/**
 * 用户在弹窗里**看到并确认**的那个目标(站点 + 服务端签发的目标身份)。
 * 入队时在临界区内与当前绑定重新比对:弹窗之后换绑、同名不同站、解绑都不会
 * 把这一段送往用户没看过的目标。
 */
data class ConfirmedUploadTarget(
    val base: String,
    val id: String,
    val label: String? = null,
) {
    fun toUploadTarget(): UploadTarget = UploadTarget(base, id, label)

    companion object {
        fun of(target: UploadTarget): ConfirmedUploadTarget =
            ConfirmedUploadTarget(target.base, target.id, target.label)
    }
}

/**
 * 一次手动上传请求。
 * @param clipRecordedAtMs 原片的采集/保存时刻(来自原片元数据);取不到传 null。
 * @param deleteOriginalOnSuccess 用户在确认卡上为这批片段**逐条勾选**的「上传成功后
 *   删除本机原件」。只有勾选了才传 true;任务会把它持久化下来,之后全局开关怎么变
 *   都不会让这条任务删除(保留)或删除(未确认)原件。默认 false。
 */
data class ManualUploadRequest(
    val contentUri: String,
    val displayName: String?,
    val sizeBytes: Long,
    val durationMs: Long?,
    val clipRecordedAtMs: Long?,
    val confirmed: ConfirmedUploadTarget,
    val deleteOriginalOnSuccess: Boolean = false,
)

/** 未建任务的原因;三种情况分别提示,不混成「已在队列」。 */
enum class ManualUploadReject {
    /** 未绑定设备。 */
    NOT_PAIRED,

    /** 有配对记录但缺可信目标(旧配对/解密失败)。 */
    TARGET_UNUSABLE,

    /** 当前绑定与用户确认的目标不一致(弹窗后换绑、同名不同站、解绑后换了人)。 */
    TARGET_CHANGED,
}

sealed interface ManualUploadOutcome {
    /** 新建了一条任务并已入队。 */
    data class Queued(
        val clientUploadId: String,
        val fileName: String,
        val target: UploadTarget,
        /** 同一内容此前已有任务送往其他目标(仅如实报告,不影响本次)。 */
        val otherTargetTaskCount: Int,
    ) : ManualUploadOutcome

    /** 同一内容已上传到用户确认的这个目标,不重复上传。 */
    data class AlreadyDone(val clientUploadId: String) : ManualUploadOutcome

    /** 同一内容在用户确认的这个目标上已有未完成任务(含暂停/待确认),不新建。 */
    data class AlreadyTracked(val clientUploadId: String, val state: String) : ManualUploadOutcome

    data class Rejected(val reason: ManualUploadReject, val message: String) : ManualUploadOutcome

    /** 原片读不到等本地失败;原件不动。 */
    data class Failed(val message: String) : ManualUploadOutcome
}

/**
 * 片库「手动上传」:用户先仅存本机,稍后主动挑一段送往**他在弹窗里确认过**的目标。
 *
 * 与自动上传的区别:不依赖「保存后自动上传」开关;必须有可信绑定;显式确认;
 * 同目标同源只保留一个任务;原件只读;目标取确认时刻的快照,不自动改投。
 */
class ManualUploadService(private val rt: ManualRuntime) {

    suspend fun enqueue(request: ManualUploadRequest): ManualUploadOutcome {
        val confirmed = request.confirmed.toUploadTarget()
        // 锁外廉价预检:目标已经对不上就不读文件
        preflight(rt.binding(), rt.hasCredentialRecord(), confirmed)?.let { return it }
        // 哈希在锁外:不占着上传锁做长时间 IO
        val sha = rt.sha256Of(request.contentUri, request.sizeBytes)
            ?: return ManualUploadOutcome.Failed("无法读取视频内容（文件可能已删除或无权限），原件保留")

        val outcome = rt.enqueueLock.withLock {
            // 锁内重读并重比对:预检与加锁之间可能发生过换绑/解绑
            val binding = rt.binding()
            preflight(binding, rt.hasCredentialRecord(), confirmed)?.let { return@withLock it }
            val target = binding!!.target

            val now = rt.now()
            val clipTime = request.clipRecordedAtMs?.takeIf { it > 0L }
            val recordedAt = clipTime ?: now
            val recordedFrom = if (clipTime != null) {
                UploadTaskEntity.RECORDED_FROM_CLIP_METADATA
            } else {
                UploadTaskEntity.RECORDED_FROM_ENQUEUE_FALLBACK
            }
            val plainId = UploadIds.stableUploadId(binding.deviceId, sha, recordedAt)
            val sameContent = rt.repo.listBySha(sha)
            // 同目标同源去重:只看「送往用户确认的这个目标」的任务
            val sameTarget = sameContent.filter { it.savedTarget()?.matches(confirmed) == true }
            sameTarget.firstOrNull { it.state == UploadTaskEntity.STATE_DONE }?.let {
                return@withLock ManualUploadOutcome.AlreadyDone(it.clientUploadId)
            }
            sameTarget.firstOrNull()?.let {
                return@withLock ManualUploadOutcome.AlreadyTracked(it.clientUploadId, it.state)
            }
            // 这个内容在此目标上还没有任务。基础 id 已被另一目标的任务占用时,
            // 改用绑定目标的 id——绝不覆盖别的目标上的任务。
            val uploadId = if (rt.repo.byId(plainId) == null) {
                plainId
            } else {
                UploadIds.targetScopedUploadId(binding.deviceId, sha, recordedAt, target.id)
            }
            rt.repo.byId(uploadId)?.let { existing ->
                return@withLock if (existing.state == UploadTaskEntity.STATE_DONE) {
                    ManualUploadOutcome.AlreadyDone(uploadId)
                } else {
                    ManualUploadOutcome.AlreadyTracked(uploadId, existing.state)
                }
            }
            val entity = UploadTaskEntity(
                clientUploadId = uploadId,
                contentUri = request.contentUri,
                fileName = "replay-" + UploadIds.fileStamp(recordedAt) + "-" + uploadId.substring(0, 8) + ".mp4",
                mimeType = "video/mp4",
                sizeBytes = request.sizeBytes,
                sha256 = sha,
                recordedAt = recordedAt,
                durationMs = request.durationMs,
                targetBase = target.base,
                targetId = target.id,
                targetLabel = target.label,
                manual = true,
                state = UploadTaskEntity.STATE_QUEUED,
                createdAt = now,
                updatedAt = now,
                recordedAtSource = recordedFrom,
                hold = null,
                // D-96：原件去向随这次确认固定下来,不读之后才可能变化的全局开关
                deleteOriginalOnSuccess = request.deleteOriginalOnSuccess,
            )
            if (!rt.repo.insertIfAbsent(entity)) {
                val existing = rt.repo.byId(uploadId)
                return@withLock if (existing?.state == UploadTaskEntity.STATE_DONE) {
                    ManualUploadOutcome.AlreadyDone(uploadId)
                } else {
                    ManualUploadOutcome.AlreadyTracked(uploadId, existing?.state ?: "")
                }
            }
            ManualUploadOutcome.Queued(
                clientUploadId = uploadId,
                fileName = entity.fileName,
                target = target,
                otherTargetTaskCount = sameContent.count { it.savedTarget()?.matches(confirmed) != true },
            )
        }
        if (outcome is ManualUploadOutcome.Queued) {
            rt.scheduler.enqueue(outcome.clientUploadId, rt.settings().wifiOnly)
            rt.log("已手动入队: ${outcome.fileName}")
        }
        return outcome
    }

    private fun preflight(
        binding: PairedUploadSnapshot?,
        credentialRecordPresent: Boolean,
        confirmed: UploadTarget,
    ): ManualUploadOutcome.Rejected? {
        if (binding == null) {
            return if (credentialRecordPresent) {
                ManualUploadOutcome.Rejected(
                    ManualUploadReject.TARGET_UNUSABLE,
                    "配对凭据存在但缺少可信目标身份（旧配对或解密失败）。请到「设备绑定」重新配对；本次不会发送任何内容，原件保留。",
                )
            } else {
                ManualUploadOutcome.Rejected(
                    ManualUploadReject.NOT_PAIRED,
                    "尚未绑定设备。请先到「设备绑定」完成配对；本次不会发送任何内容，原件保留。",
                )
            }
        }
        if (!binding.usable()) {
            return ManualUploadOutcome.Rejected(
                ManualUploadReject.TARGET_UNUSABLE,
                "当前配对缺少可信的上传目标。请重新配对；本次不会发送任何内容，原件保留。",
            )
        }
        if (!confirmed.valid() || !confirmed.matches(binding.target)) {
            return ManualUploadOutcome.Rejected(
                ManualUploadReject.TARGET_CHANGED,
                "上传目标已变化（重新配对，或换了账号、岗位、站点）。本次不会发送任何内容，原件保留；请重新确认目标后再上传。",
            )
        }
        return null
    }
}

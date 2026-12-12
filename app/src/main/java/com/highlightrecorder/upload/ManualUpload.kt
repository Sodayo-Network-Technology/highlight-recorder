package com.highlightrecorder.upload

import android.content.Context
import android.net.Uri
import com.highlightrecorder.data.FileLogger
import com.highlightrecorder.upload.db.UploadTaskEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 片库「手动上传」：用户先仅存本机，稍后主动挑一段送往本人已配对的 Drive 目标。
 *
 * 与自动上传的区别：不依赖「保存后自动上传」开关（enabled=false 仍可手动）；
 * 必须有当前可信绑定；显式用户确认；同一段重复点击只保留一个任务；原件不动；
 * 目标取当前配对快照，不自动改投。
 */
enum class ManualUploadDecision {
    NOT_PAIRED,
    INVALID_TARGET,
    ALREADY_DONE,
    ALREADY_TRACKED,
    ENQUEUE,
}

/**
 * 纯决策（便于单测）：
 * - 未配对 → NOT_PAIRED；
 * - 已配对但快照没有可信目标 → INVALID_TARGET；
 * - 同一内容已有 DONE 任务 → ALREADY_DONE（不重复上传）；
 * - 同一内容已有任何未完成任务 → ALREADY_TRACKED（用户在队列重试，不新建）；
 * - 否则 ENQUEUE。
 */
fun decideManualUpload(
    paired: Boolean,
    targetValid: Boolean,
    existingState: String?,
): ManualUploadDecision = when {
    !paired -> ManualUploadDecision.NOT_PAIRED
    !targetValid -> ManualUploadDecision.INVALID_TARGET
    existingState == UploadTaskEntity.STATE_DONE -> ManualUploadDecision.ALREADY_DONE
    existingState != null -> ManualUploadDecision.ALREADY_TRACKED
    else -> ManualUploadDecision.ENQUEUE
}

sealed class ManualUploadResult {
    data class Queued(val fileName: String, val targetLabel: String) : ManualUploadResult()
    data class Failed(val message: String) : ManualUploadResult()
    data class Rejected(val decision: ManualUploadDecision) : ManualUploadResult()
}

/**
 * 从片库 URI 创建一条手动上传任务并调度。可在 IO 线程调用（内部读文件算 SHA）。
 * 失败不删除本地文件；已存在的任务不覆盖（避免把 DONE/进行中任务改回 QUEUED）。
 */
suspend fun enqueueManualUpload(
    context: Context,
    uri: Uri,
    displayName: String?,
    sizeBytes: Long,
    durationMs: Long,
): ManualUploadResult = withContext(Dispatchers.IO) {
    val app = context.applicationContext
    val deps = Deps.get(app)
    val settings = deps.settingsRepo.snapshot()
    val binding = deps.tokenStore.uploadSnapshot()
    val target = binding?.target
    val paired = deps.tokenStore.isPaired()
    val targetValid = target?.valid() == true

    val initial = decideManualUpload(paired, targetValid, existingState = null)
    if (initial != ManualUploadDecision.ENQUEUE) {
        return@withContext ManualUploadResult.Rejected(initial)
    }
    val name = displayName ?: nameOf(app, uri)
    if (name.isNullOrEmpty()) {
        return@withContext ManualUploadResult.Failed("无法读取视频文件名，请检查存储权限后重试")
    }
    val source = ClipChunkSource(app.contentResolver, uri, sizeBytes)
    val sha256 = runCatching { sha256Of(source, sizeBytes) }.getOrNull()
        ?: return@withContext ManualUploadResult.Failed("无法读取视频内容（文件可能已删除或无权限），原件保留")
    val now = System.currentTimeMillis()
    val uploadId = UploadIds.stableUploadId(binding!!.deviceId, sha256, now)

    // 锁内检查 + 插入：重复点击/并发点击同一内容只建一个任务。
    // 先按内容 sha256 查(跨天 upload_id 会随日期变化),再按幂等键兜底。
    val decision = deps.uploadMutex.withLock {
        val existing = deps.repo.bySha(sha256) ?: deps.repo.byId(uploadId)
        val d = decideManualUpload(paired, targetValid, existing?.state)
        if (d != ManualUploadDecision.ENQUEUE) return@withLock d
        val entity = UploadTaskEntity(
            clientUploadId = uploadId,
            contentUri = uri.toString(),
            fileName = "replay-" +
                SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now)) + "-" +
                uploadId.substring(0, 8) + ".mp4",
            mimeType = "video/mp4",
            sizeBytes = sizeBytes,
            sha256 = sha256,
            recordedAt = now,
            durationMs = durationMs,
            targetBase = target!!.base,
            targetId = target.id,
            targetLabel = target.label,
            manual = true,
            state = UploadTaskEntity.STATE_QUEUED,
            createdAt = now,
            updatedAt = now,
        )
        deps.repo.insert(entity)
        ManualUploadDecision.ENQUEUE
    }
    if (decision != ManualUploadDecision.ENQUEUE) {
        return@withContext ManualUploadResult.Rejected(decision)
    }
    UploadScheduler.enqueue(app, uploadId, settings.wifiOnly)
    FileLogger.log("ManualUpload", "已手动入队: $name target=${target?.label ?: target?.id?.take(12)}")
    ManualUploadResult.Queued(name, target?.label ?: (target?.id?.take(12) ?: ""))
}

private fun nameOf(context: Context, uri: Uri): String? = runCatching {
    if (uri.scheme == "content") {
        context.contentResolver.query(
            uri,
            arrayOf(android.provider.MediaStore.Video.Media.DISPLAY_NAME),
            null, null, null,
        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    } else {
        uri.path?.substringAfterLast('/')
    }
}.getOrNull()

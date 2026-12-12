package com.highlightrecorder.upload

import com.highlightrecorder.upload.db.UploadTaskDao
import com.highlightrecorder.upload.db.UploadTaskEntity
import kotlinx.coroutines.flow.Flow

/** 上传任务仓储:所有状态迁移集中在此,Worker/协调器不直接触碰 DAO。 */
class UploadTaskRepository(private val dao: UploadTaskDao) {

    fun observeTasks(): Flow<List<UploadTaskEntity>> = dao.observeAll()

    suspend fun byId(id: String): UploadTaskEntity? = dao.byId(id)

    /** 同一内容(sha256)已存在的最近任务;片库手动上传跨天去重用。 */
    suspend fun bySha(sha256: String): UploadTaskEntity? = dao.bySha(sha256)

    suspend fun pending(): List<UploadTaskEntity> = dao.pending()

    suspend fun insert(entity: UploadTaskEntity) = dao.insert(entity)

    suspend fun delete(id: String) = dao.delete(id)

    /** 进程重启后清理僵死 UPLOADING 状态。 */
    suspend fun resetStuck() = dao.resetStuck()

    suspend fun setSha256(id: String, sha256: String): UploadTaskEntity? =
        mutate(id) { it.copy(sha256 = sha256) }

    suspend fun markUploading(id: String): UploadTaskEntity? =
        mutate(id) { it.copy(state = UploadTaskEntity.STATE_UPLOADING, lastError = null) }

    /**
     * 取消上传(WorkManager 因网络约束等停止 worker)后恢复可运行状态:
     * UPLOADING → QUEUED,清错误与退避时刻;retryCount(有界换名/重试计数)保持不变。
     * PATCH-02「取消不标重试、不清凭据」语义不变——这里只恢复任务状态。
     */
    suspend fun markQueued(id: String): UploadTaskEntity? =
        mutate(id) {
            it.copy(
                state = UploadTaskEntity.STATE_QUEUED,
                lastError = null,
                nextRetryAt = null,
            )
        }

    suspend fun updateProgress(id: String, bytes: Long, parts: Int, totalParts: Int): UploadTaskEntity? =
        mutate(id) {
            it.copy(uploadedBytes = bytes, uploadedParts = parts, totalParts = totalParts)
        }

    suspend fun markRetryWait(id: String, attempt: Int, nextRetryAt: Long?, error: String?): UploadTaskEntity? =
        mutate(id) {
            it.copy(
                state = UploadTaskEntity.STATE_RETRY_WAIT,
                retryCount = attempt,
                nextRetryAt = nextRetryAt,
                lastError = error,
            )
        }

    suspend fun markDone(id: String, serverFileId: String?): UploadTaskEntity? =
        mutate(id) {
            it.copy(
                state = UploadTaskEntity.STATE_DONE,
                serverFileId = serverFileId ?: it.serverFileId,
                uploadedBytes = it.sizeBytes,
                lastError = null,
                nextRetryAt = null,
            )
        }

    suspend fun markFailed(id: String, error: String?): UploadTaskEntity? =
        mutate(id) { it.copy(state = UploadTaskEntity.STATE_FAILED, lastError = error) }

    /** 确认不充分:保留任务/原件/凭据,不自动重传(交接 §C.3-5)。 */
    suspend fun markUnresolved(id: String, error: String?): UploadTaskEntity? =
        mutate(id) { it.copy(state = UploadTaskEntity.STATE_UNRESOLVED, lastError = error) }

    suspend fun resetForRetry(id: String) = dao.resetForRetry(id)

    /**
     * PATCH-APK-03：把单项任务的目标快照原子改到当前已验证绑定。
     * 返回 false = 状态冲突（上传中/已完成）或目标非法（调用方提示，不改队列）。
     */
    suspend fun retarget(id: String, target: UploadTarget): Boolean {
        if (!target.valid()) return false
        val rows = dao.retarget(id, target.base, target.id, target.label, System.currentTimeMillis())
        return rows == 1
    }

    /** 同名异物换名:更新 upload_id(主键)与上传文件名(契约 §7,≤3 次,由 Worker 判界)。 */
    suspend fun renameIdentity(oldId: String, newId: String, newFileName: String) {
        val current = dao.byId(oldId) ?: return
        dao.renameIdentity(
            oldId,
            // 替换行必须回到 QUEUED：换名前任务处于 UPLOADING，若 copy() 原样带过去，
            // 新 ID 会被 isUploadRunnableState() 拒绝，破坏有界换名重传。
            // retryCount 为换名计数、serverFileId 语义保持不变。
            current.copy(
                clientUploadId = newId,
                fileName = newFileName,
                state = UploadTaskEntity.STATE_QUEUED,
                lastError = null,
                nextRetryAt = null,
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    private suspend fun mutate(id: String, transform: (UploadTaskEntity) -> UploadTaskEntity): UploadTaskEntity? {
        val current = dao.byId(id) ?: return null
        val next = transform(current).copy(updatedAt = System.currentTimeMillis())
        dao.update(next)
        return next
    }
}

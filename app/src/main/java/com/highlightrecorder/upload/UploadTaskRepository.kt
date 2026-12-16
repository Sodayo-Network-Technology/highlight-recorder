package com.highlightrecorder.upload

import com.highlightrecorder.upload.db.UploadTaskDao
import com.highlightrecorder.upload.db.UploadTaskEntity
import kotlinx.coroutines.flow.Flow

/** 上传任务仓储:所有状态迁移集中在此,Worker/协调器不直接触碰 DAO。 */
class UploadTaskRepository(private val dao: UploadTaskDao) {

    fun observeTasks(): Flow<List<UploadTaskEntity>> = dao.observeAll()

    suspend fun byId(id: String): UploadTaskEntity? = dao.byId(id)

    /** 同一内容(sha256)已存在的最近任务;片库手动上传跨天去重用。 */
    suspend fun bySha(sha256: String): UploadTaskEntity? = dao.listBySha(sha256).firstOrNull()

    suspend fun pending(): List<UploadTaskEntity> = dao.pending()

    suspend fun byStates(states: Collection<String>): List<UploadTaskEntity> =
        if (states.isEmpty()) emptyList() else dao.byStates(states.toList())

    /**
     * 只在主键不存在时插入;返回 false=该 id 已有任务,且既有行**原样保留**
     * (不覆盖 DONE/进行中的状态、进度、目标快照与手动标志)。
     */
    suspend fun insertIfAbsent(entity: UploadTaskEntity): Boolean = dao.insert(entity) != -1L

    /** 同一内容(sha256)的全部任务,新的在前。 */
    suspend fun listBySha(sha256: String): List<UploadTaskEntity> = dao.listBySha(sha256)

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
        mutate(id) { it.copy(state = UploadTaskEntity.STATE_FAILED, lastError = error, hold = null) }

    /**
     * 目标未验证/已变化/站点不一致等:UNRESOLVED + 原件保留 + 零 HTTP。
     * [hold] 取 HOLD_TARGET_UNCLEAR(目标不明)或 HOLD_RESULT_UNKNOWN(上传结果未知)。
     */
    suspend fun markUnresolved(id: String, error: String?, hold: String): UploadTaskEntity? =
        mutate(id) { it.copy(state = UploadTaskEntity.STATE_UNRESOLVED, lastError = error, nextRetryAt = null, hold = hold) }

    /** 确认不充分:保留任务/原件/凭据,不自动重传(交接 §C.3-5)。 */
    suspend fun markUnresolved(id: String, error: String?): UploadTaskEntity? =
        markUnresolved(id, error, UploadTaskEntity.HOLD_RESULT_UNKNOWN)

    /**
     * 认证拒绝(401/40020):暂停任务,**保留凭据与原件**。这是独立状态,不是网络退避——
     * 重启、换网、Wi-Fi 切换都不会把它当普通离线任务重新上传。
     */
    suspend fun markAuthSuspect(id: String, attempt: Int, error: String?): UploadTaskEntity? =
        mutate(id) {
            it.copy(
                state = UploadTaskEntity.STATE_AUTH_SUSPECT,
                retryCount = attempt,
                nextRetryAt = null,
                lastError = error,
                hold = UploadTaskEntity.HOLD_AUTH_SUSPECT,
            )
        }

    /**
     * 认证恢复(受限鉴权探测通过 / 重新配对成功 / 用户逐项重试)后继续:
     * AUTH_SUSPECT → QUEUED,重试计数归零。其他状态不动,返回 null。
     */
    suspend fun releaseAuthSuspect(id: String): UploadTaskEntity? {
        val current = dao.byId(id) ?: return null
        if (current.state != UploadTaskEntity.STATE_AUTH_SUSPECT) return null
        dao.update(
            current.copy(
                state = UploadTaskEntity.STATE_QUEUED,
                retryCount = 0,
                nextRetryAt = null,
                lastError = null,
                hold = null,
                updatedAt = System.currentTimeMillis(),
            ),
        )
        return dao.byId(id)
    }

    /** 自动上传关闭:任务原样保留在队列,只记下「因关闭自动上传而未执行」。 */
    suspend fun markAutoUploadOff(id: String): UploadTaskEntity? {
        val current = dao.byId(id) ?: return null
        if (current.hold == UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF) return current
        return mutate(id) { it.copy(hold = UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF) }
    }

    /** 任务重新可以执行(自动上传已开启,或为手动任务):只清掉「自动上传关闭」标记。 */
    suspend fun clearAutoUploadHold(id: String): UploadTaskEntity? {
        val current = dao.byId(id) ?: return null
        if (current.hold != UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF) return current
        return mutate(id) { it.copy(hold = null) }
    }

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

    /**
     * D-120 #6：记录上传成功后的原件清理结果（不改变 DONE 状态、不触发重传）。
     * 同一 contentUri 可能关联多条已完成任务，它们指向同一个本机原件：
     *  - 任一任务确认删除（DELETED）后，同一原件的其他 DONE 任务同步标为 DELETED；
     *  - 某任务删除影响行数为 0（UNKNOWN）时，若同原件已有任务确认删除，则同样标为 DELETED。
     */
    suspend fun markOriginalCleanup(id: String, state: String): UploadTaskEntity? {
        val current = dao.byId(id) ?: return null
        val now = System.currentTimeMillis()
        val siblings = dao.listByContentUri(current.contentUri)
        val effective = if (state == UploadTaskEntity.ORIGINAL_CLEANUP_UNKNOWN &&
            siblings.any {
                it.state == UploadTaskEntity.STATE_DONE &&
                    it.originalCleanupState == UploadTaskEntity.ORIGINAL_CLEANUP_DELETED
            }
        ) {
            UploadTaskEntity.ORIGINAL_CLEANUP_DELETED
        } else {
            state
        }
        val updated = current.copy(originalCleanupState = effective, updatedAt = now)
        dao.update(updated)
        if (effective == UploadTaskEntity.ORIGINAL_CLEANUP_DELETED) {
            siblings.forEach { row ->
                if (row.clientUploadId != id &&
                    row.state == UploadTaskEntity.STATE_DONE &&
                    row.originalCleanupState != UploadTaskEntity.ORIGINAL_CLEANUP_DELETED
                ) {
                    dao.update(
                        row.copy(
                            originalCleanupState = UploadTaskEntity.ORIGINAL_CLEANUP_DELETED,
                            updatedAt = now,
                        ),
                    )
                }
            }
        }
        return updated
    }

    private suspend fun mutate(id: String, transform: (UploadTaskEntity) -> UploadTaskEntity): UploadTaskEntity? {
        val current = dao.byId(id) ?: return null
        val next = transform(current).copy(updatedAt = System.currentTimeMillis())
        dao.update(next)
        return next
    }
}

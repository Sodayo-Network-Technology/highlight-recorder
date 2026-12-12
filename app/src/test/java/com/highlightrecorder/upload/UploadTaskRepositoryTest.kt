package com.highlightrecorder.upload

import com.highlightrecorder.upload.db.UploadTaskDao
import com.highlightrecorder.upload.db.UploadTaskEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Codex Review 回归:任务状态迁移必须保持队列可运行性。
 *
 * 用内存 DAO 替身(实现 [UploadTaskDao],[UploadTaskDao.renameIdentity] 沿用接口默认实现
 * 的 delete+insert),不依赖 Android/Room 运行时。
 */
class UploadTaskRepositoryTest {

    /**
     * Codex P2:重命名替换行若沿用 UPLOADING,新 state 守卫会拒绝它,
     * 破坏 rename-and-retry。替换行必须是 QUEUED。
     */
    @Test
    fun renameIdentity_returnsReplacementToQueued_andKeepsRetryCount() = runBlocking {
        val dao = FakeUploadTaskDao()
        val repo = UploadTaskRepository(dao)
        dao.insert(
            task(
                id = "old-id",
                state = UploadTaskEntity.STATE_UPLOADING,
                retryCount = 2,
                lastError = "boom",
                nextRetryAt = 999L,
            ),
        )

        repo.renameIdentity("old-id", "new-id", "replay-2.mp4")

        val renamed = dao.byId("new-id")
        assertEquals("替换行必须回到 QUEUED,否则被 isUploadRunnableState 拒绝", UploadTaskEntity.STATE_QUEUED, renamed?.state)
        assertEquals("文件名按换名结果更新", "replay-2.mp4", renamed?.fileName)
        assertNull("换名后不得保留旧错误", renamed?.lastError)
        assertNull("换名后不得保留旧退避时刻", renamed?.nextRetryAt)
        assertEquals("retryCount 为有界换名计数,必须保留", 2, renamed?.retryCount)
        assertNull("旧主键行必须删除", dao.byId("old-id"))
    }

    /**
     * Codex P1:取消上传(网络约束失效)后必须能恢复可运行状态。
     */
    @Test
    fun markQueued_restoresRunnableState_keepsRetryCount() = runBlocking {
        val dao = FakeUploadTaskDao()
        val repo = UploadTaskRepository(dao)
        dao.insert(
            task(
                id = "id-1",
                state = UploadTaskEntity.STATE_UPLOADING,
                retryCount = 2,
                lastError = "取消前错误",
                nextRetryAt = 1234L,
            ),
        )

        val restored = repo.markQueued("id-1")

        assertEquals(UploadTaskEntity.STATE_QUEUED, restored?.state)
        assertNull("取消恢复须清空错误", restored?.lastError)
        assertNull("取消恢复须清空退避时刻", restored?.nextRetryAt)
        assertEquals("取消恢复不得改 retryCount", 2, restored?.retryCount)
        assertEquals("持久化行同步更新", UploadTaskEntity.STATE_QUEUED, dao.byId("id-1")?.state)
    }

    private fun task(
        id: String,
        state: String = UploadTaskEntity.STATE_QUEUED,
        retryCount: Int = 0,
        lastError: String? = null,
        nextRetryAt: Long? = null,
    ) = UploadTaskEntity(
        clientUploadId = id,
        contentUri = "content://clip/1",
        fileName = "replay.mp4",
        mimeType = "video/mp4",
        sizeBytes = 1024,
        recordedAt = 1_000L,
        state = state,
        retryCount = retryCount,
        nextRetryAt = nextRetryAt,
        lastError = lastError,
        createdAt = 1_000L,
        updatedAt = 1_000L,
    )

    private class FakeUploadTaskDao : UploadTaskDao {

        private val rows = LinkedHashMap<String, UploadTaskEntity>()
        private val state = MutableStateFlow<List<UploadTaskEntity>>(emptyList())

        private fun publish() {
            state.value = rows.values.toList()
        }

        override suspend fun insert(task: UploadTaskEntity) {
            rows[task.clientUploadId] = task
            publish()
        }

        override suspend fun update(task: UploadTaskEntity) {
            rows[task.clientUploadId] = task
            publish()
        }

        override suspend fun byId(id: String): UploadTaskEntity? = rows[id]

        override suspend fun bySha(sha256: String): UploadTaskEntity? =
            rows.values.filter { it.sha256 == sha256 }.maxByOrNull { it.createdAt }

        override suspend fun pending(): List<UploadTaskEntity> =
            rows.values
                .filter {
                    it.state == UploadTaskEntity.STATE_QUEUED ||
                        it.state == UploadTaskEntity.STATE_RETRY_WAIT
                }
                .sortedBy { it.createdAt }

        override fun observeAll(): Flow<List<UploadTaskEntity>> = state

        override suspend fun resetForRetry(id: String) {
            val row = rows[id] ?: return
            rows[id] = row.copy(
                state = UploadTaskEntity.STATE_QUEUED,
                uploadedBytes = 0,
                uploadedParts = 0,
                lastError = null,
                nextRetryAt = null,
            )
            publish()
        }

        override suspend fun resetStuck() {
            rows.replaceAll { _, row ->
                if (row.state == UploadTaskEntity.STATE_UPLOADING) {
                    row.copy(state = UploadTaskEntity.STATE_QUEUED)
                } else {
                    row
                }
            }
            publish()
        }

        override suspend fun retarget(
            id: String,
            base: String,
            targetId: String,
            label: String?,
            now: Long,
        ): Int {
            val row = rows[id] ?: return 0
            if (row.state == UploadTaskEntity.STATE_UPLOADING ||
                row.state == UploadTaskEntity.STATE_DONE
            ) {
                return 0
            }
            rows[id] = row.copy(
                targetBase = base,
                targetId = targetId,
                targetLabel = label,
                state = UploadTaskEntity.STATE_QUEUED,
                retryCount = 0,
                nextRetryAt = null,
                lastError = null,
                uploadedBytes = 0,
                uploadedParts = 0,
                updatedAt = now,
            )
            publish()
            return 1
        }

        override suspend fun delete(id: String) {
            rows.remove(id)
            publish()
        }
    }
}

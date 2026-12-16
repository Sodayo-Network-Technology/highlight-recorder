package com.highlightrecorder.upload

import com.highlightrecorder.upload.db.UploadTaskDao
import com.highlightrecorder.upload.db.UploadTaskEntity
import com.highlightrecorder.upload.testing.InMemoryUploadTaskDao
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
        val dao = InMemoryUploadTaskDao()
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
        val dao = InMemoryUploadTaskDao()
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

    /**
     * D-89:同一个 id 再入库不得覆盖既有行。旧 DAO 用 REPLACE,会把已完成/上传中的
     * 任务的目标、进度与手动标志一并覆盖掉。
     */
    @Test
    fun insertIfAbsent_keepsExistingRowUntouched() = runBlocking {
        val dao = InMemoryUploadTaskDao()
        val repo = UploadTaskRepository(dao)
        val done = task(id = "same-id", state = UploadTaskEntity.STATE_DONE).copy(
            serverFileId = "srv-1",
            uploadedBytes = 2048,
            uploadedParts = 2,
            targetBase = "https://a.example",
            targetId = "v1:" + "a".repeat(64),
            manual = true,
        )
        assertTrue(repo.insertIfAbsent(done))
        val before = dao.byId("same-id")

        val second = done.copy(
            state = UploadTaskEntity.STATE_QUEUED,
            serverFileId = null,
            uploadedBytes = 0,
            uploadedParts = 0,
            targetBase = "https://b.example",
            targetId = "v1:" + "b".repeat(64),
            manual = false,
        )
        assertEquals("insert must be refused for an existing id", false, repo.insertIfAbsent(second))

        assertEquals("existing row unchanged", before, dao.byId("same-id"))
        assertEquals(UploadTaskEntity.STATE_DONE, dao.byId("same-id")?.state)
    }

    /** D-89:认证暂停是独立状态;恢复只对 AUTH_SUSPECT 生效,其他状态不动。 */
    @Test
    fun authSuspect_isDistinctFromBackoff_andOnlyReleasesPausedRows() = runBlocking {
        val dao = InMemoryUploadTaskDao()
        val repo = UploadTaskRepository(dao)
        dao.insert(task(id = "p", state = UploadTaskEntity.STATE_QUEUED, retryCount = 1))
        dao.insert(task(id = "net", state = UploadTaskEntity.STATE_QUEUED))
        val t0 = System.currentTimeMillis()
        repo.markRetryWait("net", 2, t0 + 60_000L, "timeout")

        val paused = repo.markAuthSuspect("p", attempt = 2, error = "device revoked")
        assertEquals(UploadTaskEntity.STATE_AUTH_SUSPECT, paused?.state)
        assertEquals(UploadTaskEntity.HOLD_AUTH_SUSPECT, paused?.hold)
        assertEquals("auth pause has no backoff time", null, paused?.nextRetryAt)
        assertEquals(2, paused?.retryCount)

        val backoff = dao.byId("net")!!
        assertEquals(UploadTaskEntity.STATE_RETRY_WAIT, backoff.state)
        assertEquals("network backoff has no hold", null, backoff.hold)
        assertEquals(t0 + 60_000L, backoff.nextRetryAt)

        assertEquals(listOf("p"), repo.byStates(listOf(UploadTaskEntity.STATE_AUTH_SUSPECT)).map { it.clientUploadId })
        assertEquals("paused rows are not pending", listOf("net"), repo.pending().map { it.clientUploadId })

        assertEquals("a non-paused row is not released", null, repo.releaseAuthSuspect("net"))
        val released = repo.releaseAuthSuspect("p")
        assertEquals(UploadTaskEntity.STATE_QUEUED, released?.state)
        assertEquals(null, released?.hold)
        assertEquals(null, released?.lastError)
        assertEquals(0, released?.retryCount)
        assertEquals("releasing twice does nothing", null, repo.releaseAuthSuspect("p"))
    }

    /** D-89:目标不明与结果未知分别落 hold;改投清 hold、保留 manual 等字段。 */
    @Test
    fun unresolvedHolds_areRecordedSeparately_andRetargetClearsHoldButKeepsManual() = runBlocking {
        val dao = InMemoryUploadTaskDao()
        val repo = UploadTaskRepository(dao)
        dao.insert(task(id = "t", state = UploadTaskEntity.STATE_QUEUED))
        dao.insert(task(id = "r", state = UploadTaskEntity.STATE_QUEUED))

        assertEquals(UploadTaskEntity.HOLD_TARGET_UNCLEAR, repo.markUnresolved("t", "target changed", UploadTaskEntity.HOLD_TARGET_UNCLEAR)?.hold)
        assertEquals(UploadTaskEntity.HOLD_RESULT_UNKNOWN, repo.markUnresolved("r", "insufficient list")?.hold)

        val target = com.highlightrecorder.upload.UploadTarget("https://b.example", "v1:" + "b".repeat(64), "B")
        assertEquals(true, repo.retarget("r", target))
        val retargeted = dao.byId("r")!!
        assertEquals(UploadTaskEntity.STATE_QUEUED, retargeted.state)
        assertEquals(null, retargeted.hold)
        assertEquals(null, retargeted.lastError)
        assertEquals("https://b.example", retargeted.targetBase)

        repo.markUploading("t")
        assertEquals("a row being uploaded cannot be retargeted", false, repo.retarget("t", target))
        assertEquals(UploadTaskEntity.HOLD_TARGET_UNCLEAR, dao.byId("t")?.hold)
    }

    /** D-89:自动上传关闭只打标记,不改状态、不算尝试、不写错误;可执行时标记清除。 */
    @Test
    fun autoUploadOff_marksHoldWithoutTouchingStateOrAttempts() = runBlocking {
        val dao = InMemoryUploadTaskDao()
        val repo = UploadTaskRepository(dao)
        dao.insert(task(id = "a", state = UploadTaskEntity.STATE_QUEUED, retryCount = 4))

        val parked = repo.markAutoUploadOff("a")
        assertEquals(UploadTaskEntity.STATE_QUEUED, parked?.state)
        assertEquals(UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF, parked?.hold)
        assertEquals(4, parked?.retryCount)
        assertEquals(null, parked?.lastError)
        assertEquals("idempotent", parked, repo.markAutoUploadOff("a"))

        val resumed = repo.clearAutoUploadHold("a")
        assertEquals(null, resumed?.hold)
        assertEquals(UploadTaskEntity.STATE_QUEUED, resumed?.state)
        val unchanged = repo.clearAutoUploadHold("a")
        assertEquals("clearing twice changes nothing", resumed, unchanged)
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
}

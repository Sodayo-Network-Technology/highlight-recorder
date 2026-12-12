package com.highlightrecorder.upload

import com.highlightrecorder.upload.db.UploadTaskEntity
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 「现在为什么没有在上传」的分类:五种等待原因按持久化的 state/hold 字段区分,
 * 互不混用;历史数据(没有 hold)按既定规则归类且不会被当成普通离线任务。
 */
class UploadWaitKindTest {

    private fun row(state: String, hold: String? = null, nextRetryAt: Long? = null, lastError: String? = null) =
        UploadTaskEntity(
            clientUploadId = "id",
            contentUri = "content://clip/1",
            fileName = "a.mp4",
            mimeType = "video/mp4",
            sizeBytes = 1L,
            recordedAt = 1L,
            state = state,
            hold = hold,
            nextRetryAt = nextRetryAt,
            lastError = lastError,
            createdAt = 1L,
            updatedAt = 1L,
        )

    @Test
    fun `five waiting reasons are distinct`() {
        assertEquals(UploadWaitKind.RUNNABLE, waitKindOf(row(UploadTaskEntity.STATE_QUEUED)))
        assertEquals(UploadWaitKind.RUNNABLE, waitKindOf(row(UploadTaskEntity.STATE_UPLOADING)))
        assertEquals(UploadWaitKind.NETWORK_BACKOFF, waitKindOf(row(UploadTaskEntity.STATE_RETRY_WAIT, nextRetryAt = 99L)))
        assertEquals(UploadWaitKind.AUTH_SUSPECT, waitKindOf(row(UploadTaskEntity.STATE_AUTH_SUSPECT, hold = UploadTaskEntity.HOLD_AUTH_SUSPECT)))
        assertEquals(UploadWaitKind.AUTO_UPLOAD_OFF, waitKindOf(row(UploadTaskEntity.STATE_QUEUED, hold = UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF)))
        assertEquals(UploadWaitKind.AUTO_UPLOAD_OFF, waitKindOf(row(UploadTaskEntity.STATE_RETRY_WAIT, hold = UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF, nextRetryAt = 99L)))
        assertEquals(UploadWaitKind.TARGET_UNCLEAR, waitKindOf(row(UploadTaskEntity.STATE_UNRESOLVED, hold = UploadTaskEntity.HOLD_TARGET_UNCLEAR)))
        assertEquals(UploadWaitKind.RESULT_UNKNOWN, waitKindOf(row(UploadTaskEntity.STATE_UNRESOLVED, hold = UploadTaskEntity.HOLD_RESULT_UNKNOWN)))
        assertEquals(UploadWaitKind.FAILED, waitKindOf(row(UploadTaskEntity.STATE_FAILED)))
        assertEquals(UploadWaitKind.DONE, waitKindOf(row(UploadTaskEntity.STATE_DONE)))
    }

    @Test
    fun `hold wins over the state it is attached to`() {
        // 认证暂停绝不会被读成「排队中」或「网络退避」
        assertEquals(UploadWaitKind.AUTH_SUSPECT, waitKindOf(row(UploadTaskEntity.STATE_AUTH_SUSPECT, hold = UploadTaskEntity.HOLD_AUTH_SUSPECT, nextRetryAt = 5L)))
    }

    @Test
    fun `legacy rows without hold are classified conservatively`() {
        // D-89 之前:网络退避=RETRY_WAIT 且有重试时刻
        assertEquals(UploadWaitKind.NETWORK_BACKOFF, waitKindOf(row(UploadTaskEntity.STATE_RETRY_WAIT, nextRetryAt = 1L)))
        // D-89 之前:认证暂停与「上传未启用」都是 RETRY_WAIT 且无重试时刻——按认证暂停处理(需探测/人工),不盲传
        assertEquals(UploadWaitKind.AUTH_SUSPECT, waitKindOf(row(UploadTaskEntity.STATE_RETRY_WAIT, nextRetryAt = null, lastError = "上传未启用,请到设置页开启")))
        // D-89 之前:UNRESOLVED 只由「确认不充分」产生
        assertEquals(UploadWaitKind.RESULT_UNKNOWN, waitKindOf(row(UploadTaskEntity.STATE_UNRESOLVED, lastError = "确认不充分:目录文件数达列表上限")))
        assertEquals(UploadWaitKind.TARGET_UNCLEAR, waitKindOf(row(UploadTaskEntity.STATE_UNRESOLVED, lastError = "上传目标已变化")))
        // 自动上传关闭的标记在排队/重试状态上都成立
        assertEquals(UploadWaitKind.AUTO_UPLOAD_OFF, waitKindOf(row(UploadTaskEntity.STATE_RETRY_WAIT, hold = UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF)))
    }

    @Test
    fun `only queued and retry-wait are runnable by a scheduled work request`() {
        assertEquals(true, isUploadRunnableState(UploadTaskEntity.STATE_QUEUED))
        assertEquals(true, isUploadRunnableState(UploadTaskEntity.STATE_RETRY_WAIT))
        for (state in listOf(
            UploadTaskEntity.STATE_AUTH_SUSPECT,
            UploadTaskEntity.STATE_UNRESOLVED,
            UploadTaskEntity.STATE_FAILED,
            UploadTaskEntity.STATE_DONE,
            UploadTaskEntity.STATE_UPLOADING,
        )) {
            assertEquals("must not be runnable: $state", false, isUploadRunnableState(state))
        }
    }

    @Test
    fun `queue subtitles give a distinct sentence per waiting reason`() {
        val kinds = listOf(
            row(UploadTaskEntity.STATE_RETRY_WAIT, nextRetryAt = 5L),
            row(UploadTaskEntity.STATE_AUTH_SUSPECT, hold = UploadTaskEntity.HOLD_AUTH_SUSPECT),
            row(UploadTaskEntity.STATE_QUEUED, hold = UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF),
            row(UploadTaskEntity.STATE_UNRESOLVED, hold = UploadTaskEntity.HOLD_TARGET_UNCLEAR),
            row(UploadTaskEntity.STATE_UNRESOLVED, hold = UploadTaskEntity.HOLD_RESULT_UNKNOWN),
        )
        val subtitles = kinds.map { queueStateSubtitle(it) }
        assertEquals("five distinct explanations", 5, subtitles.toSet().size)
        subtitles.forEach { assertEquals(false, it.isBlank()) }
        assertEquals("", queueStateSubtitle(row(UploadTaskEntity.STATE_QUEUED)))
        assertEquals("", queueStateSubtitle(row(UploadTaskEntity.STATE_DONE)))
    }
}

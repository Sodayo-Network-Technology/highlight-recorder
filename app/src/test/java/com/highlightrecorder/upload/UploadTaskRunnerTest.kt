package com.highlightrecorder.upload

import com.highlightrecorder.upload.db.UploadTaskEntity
import com.highlightrecorder.upload.protocol.ListResult
import com.highlightrecorder.upload.testing.FakeUploadRuntime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 执行单条上传任务的**行为**测试:真实的 [UploadTaskRunner] + 真实的
 * [UploadTaskRepository](内存 DAO) + 记录调用次数的协议客户端。
 *
 * 覆盖:认证暂停成为独立状态(凭据/原件保留、不进 WorkManager 重试);自动上传关闭
 * 不算尝试;网络失败是普通退避且重启后续传;目标不明与结果未知分别落 hold 且零 HTTP;
 * 上传的就是原件字节。
 */
class UploadTaskRunnerTest {

    private val rt = FakeUploadRuntime()
    private val runner = UploadTaskRunner(rt)
    private val dao get() = rt.dao

    private fun row(
        id: String = "task-1",
        state: String = UploadTaskEntity.STATE_QUEUED,
        manual: Boolean = false,
        target: UploadTarget = FakeUploadRuntime.TARGET_A,
        retryCount: Int = 0,
        nextRetryAt: Long? = null,
        hold: String? = null,
        sha: String? = SHA_1,
    ) = UploadTaskEntity(
        clientUploadId = id,
        contentUri = CLIP_1,
        fileName = "replay-20270115-080000-${id.take(8)}.mp4",
        mimeType = "video/mp4",
        sizeBytes = BYTES_1.size.toLong(),
        sha256 = sha,
        recordedAt = 1_799_999_900_000L,
        durationMs = 15_000L,
        state = state,
        retryCount = retryCount,
        nextRetryAt = nextRetryAt,
        targetBase = target.base,
        targetId = target.id,
        targetLabel = target.label,
        manual = manual,
        hold = hold,
        createdAt = 1_799_999_900_000L,
        updatedAt = 1_799_999_900_000L,
    )

    private fun given(vararg rows: UploadTaskEntity) = rows.forEach { dao.put(it) }

    // ---- 认证拒绝:独立暂停状态,凭据与原件保留,不进 WorkManager 重试
    @Test
    fun `auth rejection pauses the task keeps credentials and original and is not retried by WorkManager`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        rt.putClip(CLIP_1, BYTES_1)
        given(row())
        rt.client.onUpload = { throw FakeUploadRuntime.authRejected() }

        val outcome = runner.run("task-1", runAttemptCount = 0)

        assertEquals(RunOutcome.FAILURE, outcome)
        val task = dao.byId("task-1")!!
        assertEquals("distinct state, not RETRY_WAIT", UploadTaskEntity.STATE_AUTH_SUSPECT, task.state)
        assertEquals(UploadTaskEntity.HOLD_AUTH_SUSPECT, task.hold)
        assertNull("no network backoff time", task.nextRetryAt)
        assertEquals(1, task.retryCount)
        assertEquals(UploadWaitKind.AUTH_SUSPECT, waitKindOf(task))
        assertEquals("credentials kept", FakeUploadRuntime.TARGET_A, rt.bindingState!!.target)
        assertEquals("original kept", 0, rt.deleted.size)
        assertEquals(BYTES_1.size, rt.files[CLIP_1]!!.size)
        assertEquals("exactly one upload attempt", 1, rt.client.uploads.size)
        assertEquals("no list request during upload", 0, rt.client.lists.size)
        assertEquals("a limited probe is scheduled for later", 1, rt.scheduler.authProbeScheduled)
        assertTrue(task.lastError!!.contains("重新配对"))
    }

    // ---- 已暂停的任务即使被旧 WorkRequest 再次驱动,也不会再发请求
    @Test
    fun `a stale work request cannot make a paused task upload again`() = runBlocking {
        rt.pair()
        rt.putClip(CLIP_1, BYTES_1)
        given(row(state = UploadTaskEntity.STATE_AUTH_SUSPECT, hold = UploadTaskEntity.HOLD_AUTH_SUSPECT))
        rt.client.onUpload = { throw AssertionError("must not upload") }

        val outcome = runner.run("task-1", runAttemptCount = 3)

        assertEquals(RunOutcome.FAILURE, outcome)
        assertEquals(0, rt.client.uploads.size)
        assertEquals(UploadTaskEntity.STATE_AUTH_SUSPECT, dao.byId("task-1")!!.state)
    }

    @Test
    fun `a done task is never rewritten by a late work request`() = runBlocking {
        rt.pair()
        rt.putClip(CLIP_1, BYTES_1)
        given(row(state = UploadTaskEntity.STATE_DONE))
        rt.client.onUpload = { throw AssertionError("must not upload") }

        assertEquals(RunOutcome.SUCCESS, runner.run("task-1", 0))
        assertEquals(UploadTaskEntity.STATE_DONE, dao.byId("task-1")!!.state)
        assertEquals(0, rt.client.uploads.size)
    }

    // ---- 自动上传关闭:自动任务原样留在队列,不算一次尝试、不写错误
    @Test
    fun `auto upload off parks the automatic task without counting an attempt`() = runBlocking {
        rt.pair()
        rt.putClip(CLIP_1, BYTES_1)
        given(row(manual = false))
        rt.settingsState = rt.settingsState.copy(enabled = false)
        rt.client.onUpload = { throw AssertionError("must not upload") }

        val outcome = runner.run("task-1", runAttemptCount = 0)

        assertEquals(RunOutcome.FAILURE, outcome)
        val task = dao.byId("task-1")!!
        assertEquals(UploadTaskEntity.STATE_QUEUED, task.state)
        assertEquals(UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF, task.hold)
        assertEquals("attempt not consumed", 0, task.retryCount)
        assertNull("not an error", task.lastError)
        assertEquals(UploadWaitKind.AUTO_UPLOAD_OFF, waitKindOf(task))
        assertEquals(0, rt.client.uploads.size)
    }

    // ---- 手动任务在自动上传关闭时照常执行
    @Test
    fun `manual task runs while auto upload is off`() = runBlocking {
        rt.pair()
        rt.putClip(CLIP_1, BYTES_1)
        given(row(manual = true, hold = UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF))
        rt.settingsState = rt.settingsState.copy(enabled = false)

        val outcome = runner.run("task-1", 0)

        assertEquals(RunOutcome.SUCCESS, outcome)
        val task = dao.byId("task-1")!!
        assertEquals(UploadTaskEntity.STATE_DONE, task.state)
        assertNull("hold cleared once runnable", task.hold)
        assertEquals(1, rt.client.uploads.size)
    }

    // ---- 网络失败是普通退避:有下一次重试时刻,不安排探测
    @Test
    fun `network failure is ordinary backoff`() = runBlocking {
        rt.pair()
        rt.putClip(CLIP_1, BYTES_1)
        given(row())
        rt.client.onUpload = { throw FakeUploadRuntime.networkDown() }

        val outcome = runner.run("task-1", 0)

        assertEquals(RunOutcome.RETRY, outcome)
        val task = dao.byId("task-1")!!
        assertEquals(UploadTaskEntity.STATE_RETRY_WAIT, task.state)
        assertNotNull(task.nextRetryAt)
        assertNull(task.hold)
        assertEquals(UploadWaitKind.NETWORK_BACKOFF, waitKindOf(task))
        assertEquals(0, rt.scheduler.authProbeScheduled)
    }

    // ---- 上传的就是原件字节;文件的修改时间是原片时间
    @Test
    fun `the uploaded bytes are the original and last-modified is the clip time`() = runBlocking {
        rt.pair()
        rt.putClip(CLIP_1, BYTES_1)
        given(row())
        val name = dao.byId("task-1")!!.fileName

        assertEquals(RunOutcome.SUCCESS, runner.run("task-1", 0))

        val call = rt.client.uploads.single()
        assertArrayEquals(BYTES_1, call.bytes)
        assertEquals(SHA_1, call.sha256)
        assertEquals("cloudreve://evidence/mobile", call.targetFolder)
        assertEquals(1_799_999_900_000L, call.lastModifiedMs)
        val task = dao.byId("task-1")!!
        assertEquals(UploadTaskEntity.STATE_DONE, task.state)
        assertEquals("file-$name", task.serverFileId)
        assertEquals(BYTES_1.size.toLong(), task.uploadedBytes)
    }

    // ---- 目标不明:未配对 -> UNRESOLVED + TARGET_UNCLEAR,零 HTTP
    @Test
    fun `unpaired device leaves the task unresolved with zero requests`() = runBlocking {
        rt.unpair()
        rt.putClip(CLIP_1, BYTES_1)
        given(row())

        val outcome = runner.run("task-1", 0)

        assertEquals(RunOutcome.FAILURE, outcome)
        val task = dao.byId("task-1")!!
        assertEquals(UploadTaskEntity.STATE_UNRESOLVED, task.state)
        assertEquals(UploadTaskEntity.HOLD_TARGET_UNCLEAR, task.hold)
        assertEquals(UploadWaitKind.TARGET_UNCLEAR, waitKindOf(task))
        assertEquals(0, rt.client.uploads.size)
        assertEquals(0, rt.client.lists.size)
    }

    // ---- 换绑后旧任务:目标已变化 -> 目标不明,不自动改投,零 HTTP
    @Test
    fun `task bound to a different target is not silently redirected`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_B)
        rt.putClip(CLIP_1, BYTES_1)
        given(row(target = FakeUploadRuntime.TARGET_A))

        runner.run("task-1", 0)

        val task = dao.byId("task-1")!!
        assertEquals(UploadWaitKind.TARGET_UNCLEAR, waitKindOf(task))
        assertEquals("snapshot still A", FakeUploadRuntime.TARGET_A.id, task.targetId)
        assertEquals(0, rt.client.uploads.size)
    }

    @Test
    fun `same target id on a different site is treated as a different target`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A_OTHER_SITE)
        rt.putClip(CLIP_1, BYTES_1)
        given(row(target = FakeUploadRuntime.TARGET_A))

        runner.run("task-1", 0)

        assertEquals(UploadWaitKind.TARGET_UNCLEAR, waitKindOf(dao.byId("task-1")!!))
        assertEquals(0, rt.client.uploads.size)
    }

    // ---- 同名冲突且列表可能不完整:结果未知,不自动重传
    @Test
    fun `weak confirm with a possibly truncated list is result-unknown and not auto retried`() = runBlocking {
        rt.pair()
        rt.putClip(CLIP_1, BYTES_1)
        given(row())
        rt.client.onUpload = { throw FakeUploadRuntime.weakConfirm() }
        rt.client.onList = { _, pageSize -> ListResult((1..pageSize).map { FakeUploadRuntime.remote("other-$it.mp4", 10) }, pageSize) }

        val outcome = runner.run("task-1", 0)

        assertEquals(RunOutcome.FAILURE, outcome)
        val task = dao.byId("task-1")!!
        assertEquals(UploadTaskEntity.STATE_UNRESOLVED, task.state)
        assertEquals(UploadTaskEntity.HOLD_RESULT_UNKNOWN, task.hold)
        assertEquals(UploadWaitKind.RESULT_UNKNOWN, waitKindOf(task))
        assertEquals(1, rt.client.uploads.size)
        assertEquals("only the weak-confirm list", 1, rt.client.lists.size)
    }

    // ---- 同名冲突、列表完整且无同名:同 id 重建会话重传(普通退避)
    @Test
    fun `weak confirm with a complete list re-uploads with backoff under the same id`() = runBlocking {
        rt.pair()
        rt.putClip(CLIP_1, BYTES_1)
        given(row())
        rt.client.onUpload = { throw FakeUploadRuntime.weakConfirm() }
        rt.client.onList = { _, pageSize -> ListResult(emptyList(), pageSize) }

        val outcome = runner.run("task-1", 0)

        assertEquals(RunOutcome.RETRY, outcome)
        assertEquals(UploadWaitKind.NETWORK_BACKOFF, waitKindOf(dao.byId("task-1")!!))
        assertEquals("task-1", dao.byId("task-1")!!.clientUploadId)
    }

    // ---- 同名冲突、原目标已有同名同大小:弱确认结案,不重复上传
    @Test
    fun `weak confirm finds the same file already there and marks done without re-uploading`() = runBlocking {
        rt.pair()
        rt.putClip(CLIP_1, BYTES_1)
        given(row())
        val name = dao.byId("task-1")!!.fileName
        rt.client.onUpload = { throw FakeUploadRuntime.weakConfirm() }
        rt.client.onList = { _, pageSize -> ListResult(listOf(FakeUploadRuntime.remote(name, BYTES_1.size.toLong(), "srv-9")), pageSize) }

        assertEquals(RunOutcome.SUCCESS, runner.run("task-1", 0))
        assertEquals("srv-9", dao.byId("task-1")!!.serverFileId)
        assertEquals("not uploaded a second time", 1, rt.client.uploads.size)
    }

    // ---- 超过最大尝试次数:失败,需要人工
    @Test
    fun `attempts are capped`() = runBlocking {
        rt.pair()
        rt.putClip(CLIP_1, BYTES_1)
        given(row(retryCount = ErrorPolicy.MAX_ATTEMPTS))
        rt.client.onUpload = { throw AssertionError("must not upload") }

        assertEquals(RunOutcome.FAILURE, runner.run("task-1", runAttemptCount = ErrorPolicy.MAX_ATTEMPTS))
        assertEquals(UploadWaitKind.FAILED, waitKindOf(dao.byId("task-1")!!))
        assertEquals(0, rt.client.uploads.size)
    }

    companion object {
        const val CLIP_1 = "content://media/external/video/media/1"
        val BYTES_1 = ByteArray(3000) { (it * 7 % 256).toByte() }
        val SHA_1: String = java.security.MessageDigest.getInstance("SHA-256").digest(BYTES_1)
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }
}

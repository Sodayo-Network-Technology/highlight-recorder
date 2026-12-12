package com.highlightrecorder.upload

import com.highlightrecorder.upload.db.UploadTaskEntity
import com.highlightrecorder.upload.protocol.ListResult
import com.highlightrecorder.upload.testing.FakeUploadRuntime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 队列页逐项操作的**行为**测试:重试与「确认改投」。
 *
 * 要证明的是:只有被确认的那一条任务会变;新目标等于原目标时不改写快照、不新建任务;
 * 上传中/已完成不改写;绑定或任务与用户确认时不一致则拒绝;结果不明的任务在无法核实
 * 是否已落件时不改投;认证暂停的「重试」是受限探测而不是上传。没有整队改投。
 */
class RetargetServiceTest {

    private val rt = FakeUploadRuntime()
    private val service = RetargetService(rt, rt.enqueueLock)
    private val dao get() = rt.dao

    private fun row(
        id: String,
        state: String = UploadTaskEntity.STATE_FAILED,
        target: UploadTarget? = FakeUploadRuntime.TARGET_A,
        hold: String? = null,
        manual: Boolean = false,
        retryCount: Int = 3,
        uploadedBytes: Long = 0L,
    ) = UploadTaskEntity(
        clientUploadId = id,
        contentUri = "content://clip/$id",
        fileName = "$id.mp4",
        mimeType = "video/mp4",
        sizeBytes = 500L,
        sha256 = "sha-$id",
        recordedAt = 1_799_999_900_000L,
        state = state,
        retryCount = retryCount,
        lastError = "test",
        uploadedBytes = uploadedBytes,
        targetBase = target?.base,
        targetId = target?.id,
        targetLabel = target?.label,
        manual = manual,
        hold = hold,
        createdAt = 1_799_999_900_000L,
        updatedAt = 1_799_999_900_000L,
    )

    private fun given(vararg rows: UploadTaskEntity) = rows.forEach { dao.put(it) }

    // ---- 新目标 = 原目标:不改写快照、不新建任务,按原任务重新排队
    @Test
    fun `same target is continued as the original task without creating a new one`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        given(row("t1", manual = true))

        val result = service.retarget("t1", FakeUploadRuntime.TARGET_A, FakeUploadRuntime.TARGET_A)

        assertEquals(RetargetResult.SameTarget.Requeued, result)
        assertEquals("no new task", 1, dao.rows.size)
        val task = dao.byId("t1")!!
        assertEquals("same id", "t1", task.clientUploadId)
        assertEquals(UploadTaskEntity.STATE_QUEUED, task.state)
        assertEquals("retry counter is kept by the existing retry semantics", 3, task.retryCount)
        assertTrue("manual flag kept", task.manual)
        assertEquals(FakeUploadRuntime.TARGET_A.id, task.targetId)
        assertEquals(listOf("t1"), rt.scheduler.enqueued.map { it.first })
        assertEquals(0, rt.client.uploads.size)
    }

    // ---- 弹窗后绑定又变了:拒绝,什么都不动
    @Test
    fun `binding changed since the dialog is refused`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_C)
        given(row("t1"))

        val result = service.retarget("t1", FakeUploadRuntime.TARGET_A, FakeUploadRuntime.TARGET_B)

        assertEquals(RetargetResult.Changed, result)
        val task = dao.byId("t1")!!
        assertEquals(UploadTaskEntity.STATE_FAILED, task.state)
        assertEquals(FakeUploadRuntime.TARGET_A.id, task.targetId)
        assertEquals(3, task.retryCount)
        assertEquals(0, rt.scheduler.enqueued.size)
    }

    // ---- 任务快照与弹窗时看到的不一致:拒绝
    @Test
    fun `task that no longer has the target the dialog showed is refused`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_C)
        given(row("t1", target = FakeUploadRuntime.TARGET_B)) // 另一路径已把它改成 B

        val result = service.retarget("t1", FakeUploadRuntime.TARGET_A, FakeUploadRuntime.TARGET_C)

        assertEquals(RetargetResult.Changed, result)
        assertEquals(FakeUploadRuntime.TARGET_B.id, dao.byId("t1")!!.targetId)
        assertEquals(0, rt.scheduler.enqueued.size)
    }

    // ---- 上传中/已完成:不得改写
    @Test
    fun `uploading and done tasks are never retargeted`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_B)
        given(
            row("up", state = UploadTaskEntity.STATE_UPLOADING),
            row("done", state = UploadTaskEntity.STATE_DONE),
        )

        assertEquals(RetargetResult.UploadingOrDone, service.retarget("up", FakeUploadRuntime.TARGET_A, FakeUploadRuntime.TARGET_B))
        assertEquals(RetargetResult.UploadingOrDone, service.retarget("done", FakeUploadRuntime.TARGET_A, FakeUploadRuntime.TARGET_B))
        assertEquals(RetargetResult.UploadingOrDone, service.retarget("up", FakeUploadRuntime.TARGET_A, FakeUploadRuntime.TARGET_A))
        assertEquals(UploadTaskEntity.STATE_UPLOADING, dao.byId("up")!!.state)
        assertEquals(FakeUploadRuntime.TARGET_A.id, dao.byId("up")!!.targetId)
        assertEquals(FakeUploadRuntime.TARGET_A.id, dao.byId("done")!!.targetId)
        assertEquals(0, rt.scheduler.enqueued.size)
        assertEquals(0, rt.client.uploads.size)
        assertEquals(0, rt.client.lists.size)
    }

    // ---- 改投只改这一条:相邻任务、其他字段都不动
    @Test
    fun `confirmed retarget changes only that task and enqueues it once`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_B)
        given(row("t1", manual = true, uploadedBytes = 4096), row("t2"))

        val result = service.retarget("t1", FakeUploadRuntime.TARGET_A, FakeUploadRuntime.TARGET_B)

        assertEquals(RetargetResult.Retargeted(verifiedNotLanded = false), result)
        val t1 = dao.byId("t1")!!
        assertEquals(FakeUploadRuntime.TARGET_B.id, t1.targetId)
        assertEquals(FakeUploadRuntime.TARGET_B.base, t1.targetBase)
        assertEquals(UploadTaskEntity.STATE_QUEUED, t1.state)
        assertNull("hold cleared", t1.hold)
        assertEquals("retry counter reset", 0, t1.retryCount)
        assertEquals("manual flag survives", true, t1.manual)
        assertEquals("identity fields survive", "sha-t1", t1.sha256)
        assertEquals(1_799_999_900_000L, t1.recordedAt)
        assertEquals("progress reset for the new target", 0L, t1.uploadedBytes)
        assertEquals("exactly one enqueue", 1, rt.scheduler.enqueued.size)
        assertEquals("t1", rt.scheduler.enqueued.single().first)

        val t2 = dao.byId("t2")!!
        assertEquals("neighbour untouched", UploadTaskEntity.STATE_FAILED, t2.state)
        assertEquals(FakeUploadRuntime.TARGET_A.id, t2.targetId)
        assertEquals(3, t2.retryCount)
        assertEquals(2, dao.rows.size)
    }

    // ---- 结果不明 + 原目标不是当前绑定:无法核实,不改投(防重复上传)
    @Test
    fun `result-unknown task is not retargeted when the old target cannot be verified`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_B)
        given(row("t1", state = UploadTaskEntity.STATE_UNRESOLVED, hold = UploadTaskEntity.HOLD_RESULT_UNKNOWN))
        rt.client.onUpload = { throw AssertionError("must not upload") }
        rt.client.onList = { _, _ -> throw AssertionError("no credentials for the old target: must not probe it as the new one") }

        val result = service.retarget("t1", FakeUploadRuntime.TARGET_A, FakeUploadRuntime.TARGET_B)

        val cannot = result as RetargetResult.CannotVerify
        assertTrue(cannot.reason.contains("原目标不是当前绑定"))
        val task = dao.byId("t1")!!
        assertEquals(UploadTaskEntity.STATE_UNRESOLVED, task.state)
        assertEquals(FakeUploadRuntime.TARGET_A.id, task.targetId)
        assertEquals(0, rt.scheduler.enqueued.size)
        assertEquals(0, rt.client.uploads.size)
        assertEquals(0, rt.client.lists.size)
    }

    @Test
    fun `result-unknown task without any target snapshot is not retargeted`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_B)
        given(row("legacy", state = UploadTaskEntity.STATE_UNRESOLVED, hold = UploadTaskEntity.HOLD_RESULT_UNKNOWN, target = null))

        val result = service.retarget("legacy", null, FakeUploadRuntime.TARGET_B)

        assertTrue(result is RetargetResult.CannotVerify)
        assertEquals(UploadTaskEntity.STATE_UNRESOLVED, dao.byId("legacy")!!.state)
        assertEquals(0, rt.scheduler.enqueued.size)
    }

    // ---- 落件核实(纯判定):原目标就是当前绑定时才查得到
    @Test
    fun `landed check finds the file already in the old target`() {
        rt.pair(FakeUploadRuntime.TARGET_A)
        val task = row("t1", state = UploadTaskEntity.STATE_UNRESOLVED, hold = UploadTaskEntity.HOLD_RESULT_UNKNOWN)
        val files = listOf(FakeUploadRuntime.remote(task.fileName, 500L, "srv-old"))

        assertEquals(LandedCheck.Landed("srv-old"), judgeLanded(task, rt.binding(), files, listPossiblyTruncated = false))
        assertEquals(LandedCheck.Landed("srv-old"), judgeLanded(task, rt.binding(), files, listPossiblyTruncated = true))
    }

    @Test
    fun `landed check reports not-landed only when the list is complete`() {
        rt.pair(FakeUploadRuntime.TARGET_A)
        val task = row("t1", state = UploadTaskEntity.STATE_UNRESOLVED, hold = UploadTaskEntity.HOLD_RESULT_UNKNOWN)

        assertEquals(LandedCheck.NotLanded, judgeLanded(task, rt.binding(), listOf(FakeUploadRuntime.remote("other.mp4", 1L)), false))
        val truncated = judgeLanded(task, rt.binding(), listOf(FakeUploadRuntime.remote("other.mp4", 1L)), true)
        assertTrue(truncated is LandedCheck.CannotVerify)
    }

    @Test
    fun `landed check refuses a same-name file of a different size`() {
        rt.pair(FakeUploadRuntime.TARGET_A)
        val task = row("t1", state = UploadTaskEntity.STATE_UNRESOLVED, hold = UploadTaskEntity.HOLD_RESULT_UNKNOWN)
        val files = listOf(FakeUploadRuntime.remote(task.fileName, 499L, "srv-x"))

        assertTrue(judgeLanded(task, rt.binding(), files, false) is LandedCheck.CannotVerify)
    }

    @Test
    fun `landed check cannot verify against a different binding or a failed listing`() {
        rt.pair(FakeUploadRuntime.TARGET_B)
        val task = row("t1", state = UploadTaskEntity.STATE_UNRESOLVED, hold = UploadTaskEntity.HOLD_RESULT_UNKNOWN)

        assertTrue(judgeLanded(task, rt.binding(), listOf(FakeUploadRuntime.remote(task.fileName, 500L)), false) is LandedCheck.CannotVerify)
        assertTrue(judgeLanded(task, rt.binding(), null, false) is LandedCheck.CannotVerify)
    }

    // ---- checkLanded 只查原目标;原目标 = 当前绑定且列表完整且无同名 -> 未落件
    @Test
    fun `checkLanded lists the old target once and reports not landed`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        val task = row("t1", state = UploadTaskEntity.STATE_UNRESOLVED, hold = UploadTaskEntity.HOLD_RESULT_UNKNOWN)
        given(task)
        rt.client.onList = { folder, pageSize -> ListResult(emptyList(), pageSize) }

        val result = checkLanded(rt, dao.byId("t1")!!)

        assertEquals(LandedCheck.NotLanded, result)
        assertEquals(listOf(FakeUploadRuntime.INGEST_URI to 1000), rt.client.lists)
        assertEquals(0, rt.client.uploads.size)
    }

    // ---- 认证暂停的「重试」= 受限探测:仍被拒绝 -> 不上传、保持暂停
    @Test
    fun `retry on a paused task probes and does not upload when still rejected`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        given(row("p1", state = UploadTaskEntity.STATE_AUTH_SUSPECT, hold = UploadTaskEntity.HOLD_AUTH_SUSPECT))
        rt.client.onUpload = { throw AssertionError("must not upload") }
        rt.client.onList = { _, pageSize -> throw FakeUploadRuntime.authRejected() }

        val result = service.retry("p1")

        assertEquals(RetryResult.AuthStillPaused(AuthProbeOutcome.REJECTED_AUTH), result)
        assertEquals(0, rt.client.uploads.size)
        assertEquals(1, rt.client.lists.size)
        assertEquals(UploadTaskEntity.STATE_AUTH_SUSPECT, dao.byId("p1")!!.state)
        assertEquals("retry counter untouched", 3, dao.byId("p1")!!.retryCount)
        assertEquals(0, rt.scheduler.enqueued.size)
    }

    @Test
    fun `retry on a paused task resumes it only after the probe is accepted`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        given(row("p1", state = UploadTaskEntity.STATE_AUTH_SUSPECT, hold = UploadTaskEntity.HOLD_AUTH_SUSPECT))
        rt.client.onUpload = { throw AssertionError("retry must not upload by itself") }
        rt.client.onList = { _, pageSize -> ListResult(emptyList(), pageSize) }

        val result = service.retry("p1")

        assertEquals(RetryResult.AuthResumed(1), result)
        assertEquals(UploadTaskEntity.STATE_QUEUED, dao.byId("p1")!!.state)
        assertEquals(0, rt.client.uploads.size)
        assertEquals(listOf("p1"), rt.scheduler.enqueued.map { it.first })
    }

    // ---- 失败任务的「重试」:同一条任务重新排队
    @Test
    fun `retry on a failed task requeues the same task`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        given(row("f1", manual = true))

        assertEquals(RetryResult.Requeued, service.retry("f1"))

        assertEquals(1, dao.rows.size)
        assertEquals(UploadTaskEntity.STATE_QUEUED, dao.byId("f1")!!.state)
        assertTrue(dao.byId("f1")!!.manual)
        assertEquals(listOf("f1"), rt.scheduler.enqueued.map { it.first })
    }

    @Test
    fun `retry ignores uploading and done tasks`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        given(row("up", state = UploadTaskEntity.STATE_UPLOADING), row("done", state = UploadTaskEntity.STATE_DONE))
        rt.client.onList = { _, _ -> throw AssertionError("must not probe") }

        assertEquals(RetryResult.Ignored, service.retry("up"))
        assertEquals(RetryResult.Ignored, service.retry("done"))
        assertEquals(UploadTaskEntity.STATE_UPLOADING, dao.byId("up")!!.state)
        assertEquals(0, rt.scheduler.enqueued.size)
        assertEquals(0, rt.client.lists.size)
    }

    // ---- 结果未知(落为 UNRESOLVED + RESULT_UNKNOWN)的任务不会被重试路径悄悄重传
    @Test
    fun `retry on a result-unknown task does not run any upload by itself`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        given(row("u1", state = UploadTaskEntity.STATE_UNRESOLVED, hold = UploadTaskEntity.HOLD_RESULT_UNKNOWN))
        rt.client.onUpload = { throw AssertionError("must not upload") }

        assertEquals(RetryResult.Requeued, service.retry("u1"))

        // 重新排队只是交给执行器;执行器会再走弱确认,而不是在这里直接上传
        assertEquals(0, rt.client.uploads.size)
        assertEquals(UploadTaskEntity.STATE_QUEUED, dao.byId("u1")!!.state)
    }
}

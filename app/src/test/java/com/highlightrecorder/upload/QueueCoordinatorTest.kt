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
 * 队列协调的**行为**测试:重启、Wi-Fi 切换、重新配对、自动上传开关、受限鉴权探测。
 *
 * 要证明的是:仍被拒绝的队列不会被重启/换网当成普通离线任务反复上传;
 * 探测(GET 列表 1 条)与实际上传分开计数;历史数据里「暂停且无重试时刻」的行
 * 不再被盲目重传。
 */
class QueueCoordinatorTest {

    private val rt = FakeUploadRuntime()
    private val coordinator = QueueCoordinator(rt)
    private val dao get() = rt.dao

    private fun paused(
        id: String,
        target: UploadTarget = FakeUploadRuntime.TARGET_A,
        manual: Boolean = false,
        state: String = UploadTaskEntity.STATE_AUTH_SUSPECT,
        hold: String? = UploadTaskEntity.HOLD_AUTH_SUSPECT,
        nextRetryAt: Long? = null,
    ) = UploadTaskEntity(
        clientUploadId = id,
        contentUri = "content://clip/$id",
        fileName = "$id.mp4",
        mimeType = "video/mp4",
        sizeBytes = 100L,
        sha256 = "sha-$id",
        recordedAt = 1_799_999_900_000L,
        state = state,
        retryCount = 2,
        nextRetryAt = nextRetryAt,
        lastError = if (hold == null) "历史暂停" else "设备可能被撤销或账号被冻结。(test)",
        targetBase = target.base,
        targetId = target.id,
        targetLabel = target.label,
        manual = manual,
        hold = hold,
        createdAt = 1_799_999_900_000L,
        updatedAt = 1_799_999_900_000L,
    )

    private fun given(vararg rows: UploadTaskEntity) = rows.forEach { dao.put(it) }

    private fun uploads() = rt.client.uploads.size

    private fun lists() = rt.client.lists.size

    // ---- 重启:仍被拒绝的任务不会被重新排队、不会被上传;只多一次受限探测
    @Test
    fun `restart does not requeue or re-upload a still rejected task`() = runBlocking {
        rt.pair()
        given(paused("p1"), paused("p2"))
        rt.client.onUpload = { throw AssertionError("must not upload") }
        rt.client.onList = { _, pageSize -> throw FakeUploadRuntime.authRejected() }

        val recovery = coordinator.reconcile()

        assertEquals("nothing re-enqueued on restart", 0, rt.scheduler.enqueued.size)
        assertEquals("no upload", 0, uploads())
        assertEquals("one limited probe", 1, lists())
        assertEquals("probe asks for a single entry", 1, rt.client.lists.single().second)
        assertEquals(AuthProbeOutcome.REJECTED_AUTH, recovery.outcome)
        assertEquals(0, recovery.released)
        assertEquals(2, recovery.remaining)
        assertEquals(UploadTaskEntity.STATE_AUTH_SUSPECT, dao.byId("p1")!!.state)
        assertEquals(UploadTaskEntity.STATE_AUTH_SUSPECT, dao.byId("p2")!!.state)
    }

    @Test
    fun `repeated restarts while rejected never upload and probe once per restart`() = runBlocking {
        rt.pair()
        given(paused("p1"))
        rt.client.onUpload = { throw AssertionError("must not upload") }
        rt.client.onList = { _, pageSize -> throw FakeUploadRuntime.authRejected() }

        repeat(5) { coordinator.reconcile() }

        assertEquals(0, uploads())
        assertEquals("one probe per restart, no retries inside", 5, lists())
        assertEquals(0, rt.scheduler.enqueued.size)
        assertEquals("retry count untouched by restarts", 2, dao.byId("p1")!!.retryCount)
    }

    // ---- Wi-Fi 切换、开启自动上传:都不碰暂停任务
    @Test
    fun `wifi toggle and enabling auto upload never touch paused tasks`() = runBlocking {
        rt.pair()
        given(paused("p1"))
        rt.client.onUpload = { throw AssertionError("must not upload") }
        rt.client.onList = { _, pageSize -> throw AssertionError("must not probe on these paths") }

        coordinator.onWifiOnlyChanged(false)
        coordinator.onWifiOnlyChanged(true)
        coordinator.onAutoUploadEnabled()

        assertEquals(0, rt.scheduler.enqueued.size)
        assertEquals(0, uploads())
        assertEquals(0, lists())
        assertEquals(UploadTaskEntity.STATE_AUTH_SUSPECT, dao.byId("p1")!!.state)
    }

    // ---- 普通离线任务:重启与 Wi-Fi 切换照常续传
    @Test
    fun `ordinary offline tasks are requeued on restart and wifi change`() = runBlocking {
        rt.pair()
        given(
            paused("q1", state = UploadTaskEntity.STATE_QUEUED, hold = null),
            paused("r1", state = UploadTaskEntity.STATE_RETRY_WAIT, hold = null, nextRetryAt = rt.clock + 60_000L),
            paused("m1", manual = true, state = UploadTaskEntity.STATE_QUEUED, hold = null),
        )

        coordinator.reconcile()

        assertEquals(setOf("q1", "r1", "m1"), rt.scheduler.enqueued.map { it.first }.toSet())
        assertEquals(0, lists())

        rt.scheduler.enqueued.clear()
        coordinator.onWifiOnlyChanged(false)
        assertEquals("new constraint applied", listOf(false, false, false), rt.scheduler.enqueued.map { it.second })
    }

    // ---- 自动上传关闭:自动任务不重排,手动任务照常;开启后自动任务恢复
    @Test
    fun `auto upload off keeps automatic tasks parked but requeues manual ones`() = runBlocking {
        rt.pair()
        rt.settingsState = rt.settingsState.copy(enabled = false)
        given(
            paused("a1", state = UploadTaskEntity.STATE_QUEUED, hold = UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF),
            paused("m1", manual = true, state = UploadTaskEntity.STATE_QUEUED, hold = null),
        )

        coordinator.reconcile()
        assertEquals(listOf("m1"), rt.scheduler.enqueued.map { it.first })

        rt.scheduler.enqueued.clear()
        rt.settingsState = rt.settingsState.copy(enabled = true)
        coordinator.onAutoUploadEnabled()
        assertEquals("both once auto upload is back on", setOf("a1", "m1"), rt.scheduler.enqueued.map { it.first }.toSet())
    }

    // ---- 受限探测通过:恢复同目标的暂停任务;之后由执行器上传一次
    @Test
    fun `probe accepted resumes same-target tasks and only then do they upload`() = runBlocking {
        rt.pair()
        rt.files["content://clip/p1"] = ByteArray(100) { 1 }
        given(paused("p1"))
        rt.client.onList = { _, pageSize -> ListResult(emptyList(), pageSize) }

        val recovery = coordinator.recoverAuthByProbe()

        assertEquals(AuthProbeOutcome.ACCEPTED, recovery.outcome)
        assertEquals(1, recovery.released)
        assertEquals(0, recovery.remaining)
        assertEquals("one probe", 1, lists())
        assertEquals("no upload yet", 0, uploads())
        val task = dao.byId("p1")!!
        assertEquals(UploadTaskEntity.STATE_QUEUED, task.state)
        assertNull(task.hold)
        assertEquals("retry counter reset after recovery", 0, task.retryCount)
        assertEquals("enqueued once", 1, rt.scheduler.enqueued.count { it.first == "p1" })

        // 之后才真正上传,且只传一次
        assertEquals(RunOutcome.SUCCESS, UploadTaskRunner(rt).run("p1", 0))
        assertEquals(UploadTaskEntity.STATE_DONE, dao.byId("p1")!!.state)
        assertEquals(1, uploads())

        // 再探测一次:已无暂停任务,不发任何请求
        val again = coordinator.recoverAuthByProbe()
        assertEquals(false, again.probed)
        assertEquals(1, lists())
        assertEquals(1, uploads())
    }

    @Test
    fun `probe rejected keeps the task paused with no upload`() = runBlocking {
        rt.pair()
        given(paused("p1"))
        rt.client.onUpload = { throw AssertionError("must not upload") }
        rt.client.onList = { _, pageSize -> throw FakeUploadRuntime.authRejected() }

        val recovery = coordinator.recoverAuthByProbe()

        assertEquals(AuthProbeOutcome.REJECTED_AUTH, recovery.outcome)
        assertEquals(0, recovery.released)
        assertEquals(0, uploads())
        assertEquals(UploadTaskEntity.STATE_AUTH_SUSPECT, dao.byId("p1")!!.state)
        assertEquals(0, rt.scheduler.enqueued.size)
    }

    @Test
    fun `probe network error is inconclusive and keeps the task paused`() = runBlocking {
        rt.pair()
        given(paused("p1"))
        rt.client.onList = { _, pageSize -> throw FakeUploadRuntime.networkDown() }

        val recovery = coordinator.recoverAuthByProbe()

        assertEquals(AuthProbeOutcome.NETWORK_ERROR, recovery.outcome)
        assertEquals(0, uploads())
        assertEquals(UploadTaskEntity.STATE_AUTH_SUSPECT, dao.byId("p1")!!.state)
    }

    // ---- 探测只恢复「同一目标」的任务:不同目标的暂停任务不自动改投
    @Test
    fun `probe only releases tasks whose target is the current binding`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        given(paused("same"), paused("other", target = FakeUploadRuntime.TARGET_B))
        rt.client.onList = { _, pageSize -> ListResult(emptyList(), pageSize) }

        val recovery = coordinator.recoverAuthByProbe()

        assertEquals(1, recovery.released)
        assertEquals(1, recovery.remaining)
        assertEquals(UploadTaskEntity.STATE_QUEUED, dao.byId("same")!!.state)
        assertEquals(UploadTaskEntity.STATE_AUTH_SUSPECT, dao.byId("other")!!.state)
        assertEquals("other keeps its own target", FakeUploadRuntime.TARGET_B.id, dao.byId("other")!!.targetId)
        assertEquals(listOf("same"), rt.scheduler.enqueued.map { it.first })
    }

    // ---- 重新配对:同目标直接恢复;不同目标不自动改投
    @Test
    fun `re-pairing with the same target resumes paused tasks without probing`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A, deviceId = 8L) // 新设备 id,同一岗位
        given(paused("p1"))
        rt.client.onUpload = { throw AssertionError("must not upload here") }
        rt.client.onList = { _, pageSize -> throw AssertionError("pairing already verified the credentials") }

        val released = coordinator.resumeAfterAuthRestored()

        assertEquals(1, released)
        assertEquals(0, lists())
        assertEquals(0, uploads())
        assertEquals(UploadTaskEntity.STATE_QUEUED, dao.byId("p1")!!.state)
        assertEquals(1, rt.scheduler.enqueued.size)
    }

    @Test
    fun `re-pairing with a different target does not auto-retarget`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_B)
        given(paused("p1", target = FakeUploadRuntime.TARGET_A))

        val released = coordinator.resumeAfterAuthRestored()

        assertEquals(0, released)
        assertEquals(UploadTaskEntity.STATE_AUTH_SUSPECT, dao.byId("p1")!!.state)
        assertEquals("snapshot unchanged", FakeUploadRuntime.TARGET_A.id, dao.byId("p1")!!.targetId)
        assertEquals(0, rt.scheduler.enqueued.size)
    }

    // ---- 未绑定/目标不可信:探测不下结论
    @Test
    fun `probe without a binding does nothing`() = runBlocking {
        rt.unpair()
        given(paused("p1"))

        val recovery = coordinator.recoverAuthByProbe()

        assertEquals(AuthProbeOutcome.NO_BINDING, recovery.outcome)
        assertEquals(0, lists())
        assertEquals(UploadTaskEntity.STATE_AUTH_SUSPECT, dao.byId("p1")!!.state)
    }

    // ---- 历史数据:「暂停且无重试时刻」的 RETRY_WAIT 不再被盲目重传
    @Test
    fun `legacy paused rows are probed instead of blindly re-uploaded`() = runBlocking {
        rt.pair()
        given(paused("legacy", state = UploadTaskEntity.STATE_RETRY_WAIT, hold = null, nextRetryAt = null))
        rt.client.onUpload = { throw AssertionError("must not upload") }
        rt.client.onList = { _, pageSize -> throw FakeUploadRuntime.authRejected() }

        coordinator.reconcile()

        assertEquals(0, uploads())
        assertEquals("not enqueued", 0, rt.scheduler.enqueued.size)
        assertEquals("classified as auth paused after the probe", UploadWaitKind.AUTH_SUSPECT, waitKindOf(dao.byId("legacy")!!))
    }

    @Test
    fun `legacy paused rows resume when the credentials are accepted again`() = runBlocking {
        rt.pair()
        given(paused("legacy", state = UploadTaskEntity.STATE_RETRY_WAIT, hold = null, nextRetryAt = null))
        rt.client.onUpload = { throw AssertionError("must not upload") }
        rt.client.onList = { _, pageSize -> ListResult(emptyList(), pageSize) }

        coordinator.reconcile()

        assertEquals(0, uploads())
        assertEquals(listOf("legacy"), rt.scheduler.enqueued.map { it.first })
        assertEquals(UploadTaskEntity.STATE_QUEUED, dao.byId("legacy")!!.state)
    }

    @Test
    fun `legacy paused automatic rows are parked without any request when auto upload is off`() = runBlocking {
        rt.pair()
        rt.settingsState = rt.settingsState.copy(enabled = false)
        given(paused("legacy", manual = false, state = UploadTaskEntity.STATE_RETRY_WAIT, hold = null, nextRetryAt = null))
        rt.client.onUpload = { throw AssertionError("must not upload") }
        rt.client.onList = { _, pageSize -> throw AssertionError("must not probe while uploads are off") }

        coordinator.reconcile()

        assertEquals(0, uploads())
        assertEquals(0, lists())
        assertEquals(UploadWaitKind.AUTO_UPLOAD_OFF, waitKindOf(dao.byId("legacy")!!))
    }

    // ---- 普通退避的历史行(有重试时刻)照常重排
    @Test
    fun `legacy backoff rows with a retry time are still requeued`() = runBlocking {
        rt.pair()
        given(paused("backoff", state = UploadTaskEntity.STATE_RETRY_WAIT, hold = null, nextRetryAt = rt.clock + 1_000L))

        coordinator.reconcile()

        assertEquals(listOf("backoff"), rt.scheduler.enqueued.map { it.first })
        assertEquals(0, lists())
    }

    // ---- 重启把中断的 UPLOADING 放回队列并续传
    @Test
    fun `interrupted upload is put back to the queue on restart`() = runBlocking {
        rt.pair()
        given(paused("up", state = UploadTaskEntity.STATE_UPLOADING, hold = null))

        coordinator.reconcile()

        assertEquals(UploadTaskEntity.STATE_QUEUED, dao.byId("up")!!.state)
        assertEquals(listOf("up"), rt.scheduler.enqueued.map { it.first })
    }

    // ---- 保存回调(自动路径):默认关闭时不建任务;开启时建任务并排队一次
    @Test
    fun `saving a clip with auto upload off creates no task`() = runBlocking {
        rt.pair()
        rt.settingsState = rt.settingsState.copy(enabled = false)

        coordinator.onClipSaved(SavedClip("content://new", 10L, 5_000L))

        assertTrue(dao.rows.isEmpty())
        assertTrue(rt.scheduler.enqueued.isEmpty())
    }

    @Test
    fun `saving a clip with auto upload on creates one automatic task with save time as clip time`() = runBlocking {
        rt.pair()
        rt.clock = 1_800_000_000_000L
        rt.putClip("content://new", ByteArray(10) { 3 })

        coordinator.onClipSaved(SavedClip("content://new", 10L, 5_000L))

        val task = dao.rows.values.single()
        assertEquals(false, task.manual)
        assertEquals(UploadTaskEntity.STATE_QUEUED, task.state)
        assertEquals("save event is the clip time", rt.clock, task.recordedAt)
        assertEquals(UploadTaskEntity.RECORDED_FROM_SAVE_EVENT, task.recordedAtSource)
        assertEquals(rt.clock, task.createdAt)
        assertEquals(FakeUploadRuntime.TARGET_A.id, task.targetId)
        assertEquals(1, rt.scheduler.enqueued.size)
    }
}

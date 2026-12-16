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
 * D-122（review discussion_r4951580268）：旧版本留下的「孤儿暂停行」
 * （RETRY_WAIT + nextRetryAt=null + hold=null）在离线启动后不能原样滞留；
 * 显式重试、回前台与启动协调共用同一判定/归一化（归一化为 AUTH_SUSPECT），
 * 只有受限鉴权探测通过且目标等于当前绑定才恢复，且一次显式重试只探测一次、
 * 只调度一次；不简单放行所有 RETRY_WAIT。
 */
class LegacyPausedRecoveryTest {

    private val rt = FakeUploadRuntime()
    private val coordinator = QueueCoordinator(rt)
    private val service = RetargetService(rt, rt.enqueueLock)
    private val dao get() = rt.dao

    private fun legacy(
        id: String,
        target: UploadTarget = FakeUploadRuntime.TARGET_A,
        manual: Boolean = false,
        nextRetryAt: Long? = null,
        hold: String? = null,
        state: String = UploadTaskEntity.STATE_RETRY_WAIT,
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
        lastError = if (hold == null) "历史暂停" else "测试 hold",
        targetBase = target.base,
        targetId = target.id,
        targetLabel = target.label,
        manual = manual,
        hold = hold,
        createdAt = 1_799_999_900_000L,
        updatedAt = 1_799_999_900_000L,
    )

    private fun given(vararg rows: UploadTaskEntity) = rows.forEach { dao.put(it) }

    private fun putOriginal(id: String) {
        rt.putClip("content://clip/$id", ByteArray(100) { 7 })
    }

    private fun assertOriginalKept(id: String) {
        val uri = "content://clip/$id"
        assertEquals("original bytes unchanged", 100, rt.files[uri]?.size)
        assertTrue("original not deleted", rt.deleted.isEmpty())
    }

    // ---- 核心缺陷复现:离线启动 → 恢复网络 → 不重启点「重试」→ 有效认证同目标 → 恢复
    @Test
    fun `offline startup normalizes legacy row and explicit retry recovers once after network returns`() =
        runBlocking {
            rt.pair(FakeUploadRuntime.TARGET_A)
            putOriginal("legacy")
            given(legacy("legacy"))
            rt.client.onList = { _, _ -> throw FakeUploadRuntime.networkDown() }

            val startup = coordinator.reconcile()

            assertEquals(AuthProbeOutcome.NETWORK_ERROR, startup.outcome)
            assertEquals("startup probes once", 1, rt.client.lists.size)
            assertEquals("nothing enqueued while inconclusive", 0, rt.scheduler.enqueued.size)
            assertEquals(0, rt.client.uploads.size)
            val normalized = dao.byId("legacy")!!
            assertEquals(
                "offline startup must not leave the orphan RETRY_WAIT row in place",
                UploadTaskEntity.STATE_AUTH_SUSPECT,
                normalized.state,
            )
            assertEquals(UploadTaskEntity.HOLD_AUTH_SUSPECT, normalized.hold)
            assertEquals("target snapshot unchanged", FakeUploadRuntime.TARGET_A.id, normalized.targetId)
            assertEquals("retry count unchanged until recovery", 2, normalized.retryCount)
            assertOriginalKept("legacy")

            // 网络恢复:不重启 App,用户直接点「重试」
            rt.client.onList = { _, pageSize -> ListResult(emptyList(), pageSize) }
            val retry = service.retry("legacy")

            assertEquals(RetryResult.AuthResumed(1), retry)
            assertEquals("exactly one probe for the explicit retry", 2, rt.client.lists.size)
            assertEquals("exactly one schedule", listOf("legacy"), rt.scheduler.enqueued.map { it.first })
            assertEquals(1, rt.scheduler.count("legacy"))
            assertEquals("retry only probes and schedules, never uploads by itself", 0, rt.client.uploads.size)
            val queued = dao.byId("legacy")!!
            assertEquals(UploadTaskEntity.STATE_QUEUED, queued.state)
            assertNull(queued.hold)
            assertEquals("auth recovery resets retry count", 0, queued.retryCount)
            assertEquals(FakeUploadRuntime.TARGET_A.id, queued.targetId)
            assertOriginalKept("legacy")

            // 之后 Worker 真正执行:恰好上传一次(调度一次 ≠ 落件一次)
            assertEquals(RunOutcome.SUCCESS, UploadTaskRunner(rt).run("legacy", 0))
            assertEquals(1, rt.client.uploads.size)
            assertEquals(UploadTaskEntity.STATE_DONE, dao.byId("legacy")!!.state)
        }

    // ---- 回前台路径(recoverAuthByProbe)与启动协调共用旧行归一化
    @Test
    fun `foreground probe uses the same legacy normalization and recovers once`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        putOriginal("legacy")
        given(legacy("legacy"))
        rt.client.onList = { _, _ -> throw FakeUploadRuntime.networkDown() }
        coordinator.reconcile()
        assertEquals(1, rt.client.lists.size)
        assertEquals(UploadTaskEntity.STATE_AUTH_SUSPECT, dao.byId("legacy")!!.state)

        rt.client.onList = { _, pageSize -> ListResult(emptyList(), pageSize) }
        val foreground = coordinator.recoverAuthByProbe()

        assertEquals(AuthProbeOutcome.ACCEPTED, foreground.outcome)
        assertEquals(1, foreground.released)
        assertEquals(0, foreground.remaining)
        assertEquals("one probe on foreground resume", 2, rt.client.lists.size)
        assertEquals(listOf("legacy"), rt.scheduler.enqueued.map { it.first })
        assertEquals(UploadTaskEntity.STATE_QUEUED, dao.byId("legacy")!!.state)
        assertOriginalKept("legacy")
    }

    // ---- 启动协调在认证被接受时只探测一次、只调度一次(归一化 + 恢复不重复)
    @Test
    fun `startup reconcile with accepted auth releases and schedules legacy row exactly once`() =
        runBlocking {
            rt.pair(FakeUploadRuntime.TARGET_A)
            given(legacy("legacy"))
            rt.client.onList = { _, pageSize -> ListResult(emptyList(), pageSize) }

            val recovery = coordinator.reconcile()

            assertEquals(AuthProbeOutcome.ACCEPTED, recovery.outcome)
            assertEquals(1, recovery.released)
            assertEquals(0, recovery.remaining)
            assertEquals(1, rt.client.lists.size)
            assertEquals(listOf("legacy"), rt.scheduler.enqueued.map { it.first })
            assertEquals(UploadTaskEntity.STATE_QUEUED, dao.byId("legacy")!!.state)
            assertEquals(0, rt.client.uploads.size)
        }

    // ---- 显式重试后的鉴权结果分支(表驱动):只有有效认证且同一可信目标才恢复
    private data class RetryCase(
        val name: String,
        val prepareAfterStartup: (FakeUploadRuntime) -> Unit,
        val onList: suspend (folder: String, pageSize: Int) -> ListResult,
        val expected: RetryResult,
        val expectedState: String,
        val expectedKind: UploadWaitKind,
        val expectedListsAfterRetry: Int,
        val expectedEnqueued: Int,
    )

    @Test
    fun `explicit retry probe outcomes only resume valid auth for the same trusted target`() =
        runBlocking {
            val cases = listOf(
                RetryCase(
                    name = "accepted same target",
                    prepareAfterStartup = {},
                    onList = { _, ps -> ListResult(emptyList(), ps) },
                    expected = RetryResult.AuthResumed(1),
                    expectedState = UploadTaskEntity.STATE_QUEUED,
                    expectedKind = UploadWaitKind.RUNNABLE,
                    expectedListsAfterRetry = 1,
                    expectedEnqueued = 1,
                ),
                RetryCase(
                    name = "auth rejected",
                    prepareAfterStartup = {},
                    onList = { _, _ -> throw FakeUploadRuntime.authRejected() },
                    expected = RetryResult.AuthStillPaused(AuthProbeOutcome.REJECTED_AUTH),
                    expectedState = UploadTaskEntity.STATE_AUTH_SUSPECT,
                    expectedKind = UploadWaitKind.AUTH_SUSPECT,
                    expectedListsAfterRetry = 1,
                    expectedEnqueued = 0,
                ),
                RetryCase(
                    name = "network error (inconclusive)",
                    prepareAfterStartup = {},
                    onList = { _, _ -> throw FakeUploadRuntime.networkDown() },
                    expected = RetryResult.AuthStillPaused(AuthProbeOutcome.NETWORK_ERROR),
                    expectedState = UploadTaskEntity.STATE_AUTH_SUSPECT,
                    expectedKind = UploadWaitKind.AUTH_SUSPECT,
                    expectedListsAfterRetry = 1,
                    expectedEnqueued = 0,
                ),
                RetryCase(
                    name = "other rejection (inconclusive)",
                    prepareAfterStartup = {},
                    onList = { _, _ -> throw FakeUploadRuntime.permanent() },
                    expected = RetryResult.AuthStillPaused(AuthProbeOutcome.REJECTED_OTHER),
                    expectedState = UploadTaskEntity.STATE_AUTH_SUSPECT,
                    expectedKind = UploadWaitKind.AUTH_SUSPECT,
                    expectedListsAfterRetry = 1,
                    expectedEnqueued = 0,
                ),
                RetryCase(
                    name = "target changed (workspace switched)",
                    prepareAfterStartup = { it.pair(FakeUploadRuntime.TARGET_B) },
                    onList = { _, ps -> ListResult(emptyList(), ps) },
                    expected = RetryResult.AuthTargetDiffers,
                    expectedState = UploadTaskEntity.STATE_AUTH_SUSPECT,
                    expectedKind = UploadWaitKind.AUTH_SUSPECT,
                    expectedListsAfterRetry = 1,
                    expectedEnqueued = 0,
                ),
                RetryCase(
                    name = "no binding",
                    prepareAfterStartup = { it.unpair() },
                    onList = { _, _ -> throw AssertionError("must not probe without binding") },
                    expected = RetryResult.AuthStillPaused(AuthProbeOutcome.NO_BINDING),
                    expectedState = UploadTaskEntity.STATE_AUTH_SUSPECT,
                    expectedKind = UploadWaitKind.AUTH_SUSPECT,
                    expectedListsAfterRetry = 0,
                    expectedEnqueued = 0,
                ),
            )
            for (case in cases) {
                val rt = FakeUploadRuntime()
                val coordinator = QueueCoordinator(rt)
                val service = RetargetService(rt, rt.enqueueLock)
                rt.pair(FakeUploadRuntime.TARGET_A)
                rt.putClip("content://clip/legacy", ByteArray(100) { 7 })
                rt.dao.put(legacy("legacy"))
                // 离线启动:归一化旧行,探测无结论
                rt.client.onList = { _, _ -> throw FakeUploadRuntime.networkDown() }
                coordinator.reconcile()
                val listsAtStartup = rt.client.lists.size
                assertTrue("${case.name}: startup normalized to auth pause", waitKindOf(rt.dao.byId("legacy")!!) == UploadWaitKind.AUTH_SUSPECT)
                assertTrue("${case.name}: no upload on startup", rt.client.uploads.isEmpty())

                case.prepareAfterStartup(rt)
                rt.client.onList = case.onList
                val result = service.retry("legacy")

                assertEquals("${case.name}: retry result", case.expected, result)
                assertEquals(
                    "${case.name}: exactly one probe on retry (or none without binding)",
                    listsAtStartup + case.expectedListsAfterRetry,
                    rt.client.lists.size,
                )
                assertEquals("${case.name}: no upload from retry", 0, rt.client.uploads.size)
                assertEquals("${case.name}: schedules only when resumed", case.expectedEnqueued, rt.scheduler.enqueued.size)
                val row = rt.dao.byId("legacy")!!
                assertEquals("${case.name}: state", case.expectedState, row.state)
                assertEquals("${case.name}: wait kind", case.expectedKind, waitKindOf(row))
                assertEquals(
                    "${case.name}: saved target never changes",
                    FakeUploadRuntime.TARGET_A.id,
                    row.targetId,
                )
                assertEquals(
                    "${case.name}: saved target base never changes",
                    FakeUploadRuntime.TARGET_A.base,
                    row.targetBase,
                )
                assertEquals(
                    "${case.name}: original bytes kept",
                    100,
                    rt.files["content://clip/legacy"]?.size,
                )
                assertTrue("${case.name}: delete never called", rt.deleted.isEmpty())
            }
        }

    // ---- 自动上传关闭:自动旧任务不发送(归为 AUTO_UPLOAD_OFF,不探测/不调度),显式重试也不发送
    @Test
    fun `automatic legacy row stays parked without probe or schedule when auto upload is off`() =
        runBlocking {
            rt.pair(FakeUploadRuntime.TARGET_A)
            rt.settingsState = rt.settingsState.copy(enabled = false)
            putOriginal("legacy")
            given(legacy("legacy", manual = false))
            rt.client.onList = { _, _ -> throw AssertionError("must not probe while auto upload is off") }

            val startup = coordinator.reconcile()

            assertEquals(false, startup.probed)
            assertEquals(0, rt.client.lists.size)
            assertEquals(0, rt.scheduler.enqueued.size)
            assertEquals(0, rt.client.uploads.size)
            val parked = dao.byId("legacy")!!
            assertEquals(UploadWaitKind.AUTO_UPLOAD_OFF, waitKindOf(parked))
            assertEquals(UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF, parked.hold)
            assertEquals(FakeUploadRuntime.TARGET_A.id, parked.targetId)

            // 用户显式点重试仍不得让自动任务在自动上传关闭时发送
            // (按原契约重置并交给 Worker;Worker 依据 canRunTask 再次停靠,零 HTTP)
            val retry = service.retry("legacy")
            assertEquals(RetryResult.Requeued, retry)
            assertEquals(0, rt.client.lists.size)
            assertEquals(1, rt.scheduler.enqueued.size)
            assertEquals(0, rt.client.uploads.size)
            assertEquals(RunOutcome.FAILURE, UploadTaskRunner(rt).run("legacy", 0))
            assertEquals("automatic task must not upload while auto upload is off", 0, rt.client.uploads.size)
            assertEquals(UploadWaitKind.AUTO_UPLOAD_OFF, waitKindOf(dao.byId("legacy")!!))
            assertOriginalKept("legacy")
        }

    // ---- 手动任务不受自动上传开关误拦;恢复后只调度一次,执行器真正上传一次
    @Test
    fun `manual legacy row is not blocked by auto upload off and is scheduled once`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        rt.settingsState = rt.settingsState.copy(enabled = false)
        putOriginal("m1")
        given(legacy("m1", manual = true))
        rt.client.onList = { _, pageSize -> ListResult(emptyList(), pageSize) }

        val recovery = coordinator.reconcile()

        assertEquals(AuthProbeOutcome.ACCEPTED, recovery.outcome)
        assertEquals(1, recovery.released)
        assertEquals(1, rt.client.lists.size)
        assertEquals(listOf("m1"), rt.scheduler.enqueued.map { it.first })
        val queued = dao.byId("m1")!!
        assertEquals(UploadTaskEntity.STATE_QUEUED, queued.state)
        assertTrue("manual flag kept", queued.manual)

        assertEquals(RunOutcome.SUCCESS, UploadTaskRunner(rt).run("m1", 0))
        assertEquals(1, rt.client.uploads.size)
        assertEquals(UploadTaskEntity.STATE_DONE, dao.byId("m1")!!.state)
    }

    // ---- 反例:正常定时重试(RETRY_WAIT + nextRetryAt)与已有 hold 行不被当成旧暂停行
    @Test
    fun `normal scheduled retry is never probed or normalized as legacy pause`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        val due = rt.clock + 60_000L
        given(legacy("backoff", nextRetryAt = due))
        rt.client.onList = { _, _ -> throw AssertionError("must not auth-probe a scheduled retry") }

        coordinator.reconcile()

        assertEquals(0, rt.client.lists.size)
        assertEquals(0, rt.client.uploads.size)
        val row = dao.byId("backoff")!!
        assertEquals(UploadTaskEntity.STATE_RETRY_WAIT, row.state)
        assertEquals(due, row.nextRetryAt)
        assertNull(row.hold)
        assertEquals(UploadWaitKind.NETWORK_BACKOFF, waitKindOf(row))
        assertEquals(listOf("backoff"), rt.scheduler.enqueued.map { it.first })

        // 显式重试走原路径(重新排队),不做鉴权探测
        val retry = service.retry("backoff")
        assertEquals(RetryResult.Requeued, retry)
        assertEquals(0, rt.client.lists.size)
        assertEquals(UploadTaskEntity.STATE_QUEUED, dao.byId("backoff")!!.state)
        assertNull(dao.byId("backoff")!!.nextRetryAt)
    }

    // ---- 显式重试直接命中旧行(未先经启动协调)同样归一化并经一次真实探测恢复
    @Test
    fun `explicit retry on a legacy manual row resumes even when auto upload is off`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        rt.settingsState = rt.settingsState.copy(enabled = false)
        putOriginal("m1")
        given(legacy("m1", manual = true))
        rt.client.onList = { _, pageSize -> ListResult(emptyList(), pageSize) }

        val retry = service.retry("m1")

        assertEquals(RetryResult.AuthResumed(1), retry)
        assertEquals(1, rt.client.lists.size)
        assertEquals(listOf("m1"), rt.scheduler.enqueued.map { it.first })
        assertEquals(UploadTaskEntity.STATE_QUEUED, dao.byId("m1")!!.state)
        assertTrue(dao.byId("m1")!!.manual)
        assertEquals(0, rt.client.uploads.size)
        assertOriginalKept("m1")
    }

    // ---- 反例:谓词只认「RETRY_WAIT + nextRetryAt=null + hold=null」,不简单放行所有 RETRY_WAIT
    @Test
    fun `legacy paused predicate only matches orphan retry-wait rows`() {
        data class Case(
            val label: String,
            val state: String,
            val nextRetryAt: Long?,
            val hold: String?,
            val expected: Boolean,
        )
        val cases = listOf(
            Case("orphan RETRY_WAIT", UploadTaskEntity.STATE_RETRY_WAIT, null, null, true),
            Case("normal scheduled RETRY_WAIT", UploadTaskEntity.STATE_RETRY_WAIT, 1L, null, false),
            Case("RETRY_WAIT with time and hold", UploadTaskEntity.STATE_RETRY_WAIT, 1L, UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF, false),
            Case("RETRY_WAIT with AUTO_UPLOAD_OFF hold", UploadTaskEntity.STATE_RETRY_WAIT, null, UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF, false),
            Case("RETRY_WAIT with AUTH_SUSPECT hold", UploadTaskEntity.STATE_RETRY_WAIT, null, UploadTaskEntity.HOLD_AUTH_SUSPECT, false),
            Case("RETRY_WAIT with TARGET_UNCLEAR hold", UploadTaskEntity.STATE_RETRY_WAIT, null, UploadTaskEntity.HOLD_TARGET_UNCLEAR, false),
            Case("RETRY_WAIT with RESULT_UNKNOWN hold", UploadTaskEntity.STATE_RETRY_WAIT, null, UploadTaskEntity.HOLD_RESULT_UNKNOWN, false),
            Case("QUEUED without hold", UploadTaskEntity.STATE_QUEUED, null, null, false),
            Case("QUEUED with AUTO_UPLOAD_OFF hold", UploadTaskEntity.STATE_QUEUED, null, UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF, false),
            Case("AUTH_SUSPECT", UploadTaskEntity.STATE_AUTH_SUSPECT, null, UploadTaskEntity.HOLD_AUTH_SUSPECT, false),
            Case("UNRESOLVED", UploadTaskEntity.STATE_UNRESOLVED, null, UploadTaskEntity.HOLD_RESULT_UNKNOWN, false),
            Case("FAILED", UploadTaskEntity.STATE_FAILED, null, null, false),
            Case("DONE", UploadTaskEntity.STATE_DONE, null, null, false),
            Case("UPLOADING", UploadTaskEntity.STATE_UPLOADING, null, null, false),
        )
        for (c in cases) {
            val row = legacy("x", state = c.state, nextRetryAt = c.nextRetryAt, hold = c.hold)
            assertEquals(c.label, c.expected, isLegacyPausedRow(row))
        }
    }

    // ---- 一次显式重试只探测一次;同目标多条旧行各只调度一次
    @Test
    fun `one explicit retry probes once and schedules each same-target legacy row once`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        given(legacy("l1"), legacy("l2"))
        rt.client.onList = { _, _ -> throw FakeUploadRuntime.networkDown() }
        coordinator.reconcile()
        assertEquals(1, rt.client.lists.size)
        assertEquals(0, rt.scheduler.enqueued.size)

        rt.client.onList = { _, pageSize -> ListResult(emptyList(), pageSize) }
        val result = service.retry("l1")

        assertEquals(RetryResult.AuthResumed(2), result)
        assertEquals("exactly one probe for the explicit retry", 2, rt.client.lists.size)
        assertEquals(2, rt.scheduler.enqueued.size)
        assertEquals(1, rt.scheduler.count("l1"))
        assertEquals(1, rt.scheduler.count("l2"))
        assertEquals(UploadTaskEntity.STATE_QUEUED, dao.byId("l1")!!.state)
        assertEquals(UploadTaskEntity.STATE_QUEUED, dao.byId("l2")!!.state)
        assertEquals(0, rt.client.uploads.size)
    }

    @Test
    fun `row that already has a hold is not normalized or probed`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        rt.settingsState = rt.settingsState.copy(enabled = false)
        given(legacy("held", hold = UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF))
        rt.client.onList = { _, _ -> throw AssertionError("must not probe a held row") }

        val recovery = coordinator.reconcile()

        assertEquals(false, recovery.probed)
        assertEquals(0, rt.client.lists.size)
        assertEquals(0, rt.scheduler.enqueued.size)
        val row = dao.byId("held")!!
        assertEquals(UploadTaskEntity.STATE_RETRY_WAIT, row.state)
        assertEquals(UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF, row.hold)
    }
}

package com.highlightrecorder.upload

import com.highlightrecorder.upload.db.UploadTaskEntity
import com.highlightrecorder.upload.testing.FakeUploadRuntime
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 原件去向的任务级承诺（D-96；D-97 补「上传进行中关掉」），只用内存替身与合成字节，不碰任何真实文件。
 *
 * 删除本机原件必须同时满足：
 *  1. 这条任务入队时用户明确确认过删除（deleteOriginalOnSuccess == true）；
 *  2. 执行开始时全局「上传成功后删除本地原件」是开的；
 *  3. 上传与文件 ID 查询都结束后，重新读到的全局开关仍然是开的（D-97）。
 * 确认时保留的任务、历史任务（列为 null）、失败、弱确认结案、读取或删除失败、取消，一律不删。
 */
class OriginalPolicyTest {

    private val rt = FakeUploadRuntime()
    private val runner = UploadTaskRunner(rt)
    private val dao get() = rt.dao
    private val uri = "content://media/external/video/media/d96-1"
    private val bytes = ByteArray(2400) { (it * 13 % 256).toByte() }

    private fun setUpClip() {
        rt.pair(FakeUploadRuntime.TARGET_A)
        rt.putClip(uri, bytes)
    }

    private fun row(
        id: String = "task-d96",
        manual: Boolean = true,
        state: String = UploadTaskEntity.STATE_QUEUED,
        policy: Boolean? = null,
    ) = UploadTaskEntity(
        clientUploadId = id,
        contentUri = uri,
        fileName = "replay-20270115-080000-$id.mp4",
        mimeType = "video/mp4",
        sizeBytes = bytes.size.toLong(),
        sha256 = null,
        recordedAt = 1_799_999_900_000L,
        durationMs = 15_000L,
        state = state,
        targetBase = FakeUploadRuntime.TARGET_A.base,
        targetId = FakeUploadRuntime.TARGET_A.id,
        targetLabel = FakeUploadRuntime.TARGET_A.label,
        manual = manual,
        createdAt = 1_799_999_900_000L,
        updatedAt = 1_799_999_900_000L,
        deleteOriginalOnSuccess = policy,
    )

    // ---- 默认：全局关、任务保留 → 上传成功，原件还在
    @Test
    fun `default keeps the original after a successful upload`() = runBlocking {
        setUpClip()
        dao.put(row(policy = false))
        rt.settingsState = UploadSettings(enabled = true, serverUrl = FakeUploadRuntime.SITE, deleteAfterUpload = false)

        assertEquals(RunOutcome.SUCCESS, runner.run("task-d96", 0))

        assertEquals(1, rt.client.uploads.size)
        assertEquals("original kept", 0, rt.deleted.size)
        assertEquals(bytes.size, rt.files[uri]!!.size)
    }

    // ---- 用户为这条任务明确确认删除，且执行时全局仍开 → 成功后删除一次
    @Test
    fun `explicitly confirmed deletion removes the original once after direct success`() = runBlocking {
        setUpClip()
        dao.put(row(policy = true))
        rt.settingsState = UploadSettings(enabled = true, serverUrl = FakeUploadRuntime.SITE, deleteAfterUpload = true)

        assertEquals(RunOutcome.SUCCESS, runner.run("task-d96", 0))

        assertEquals(listOf(uri), rt.deleted)
        assertEquals(UploadTaskEntity.STATE_DONE, dao.byId("task-d96")!!.state)
    }

    // ---- 确认保留后，排队期间把全局开关改成删除 → 旧任务不得据此删除
    @Test
    fun `task confirmed to keep is not deleted when the global switch is turned on while queued`() = runBlocking {
        setUpClip()
        dao.put(row(policy = false))
        rt.settingsState = UploadSettings(enabled = true, serverUrl = FakeUploadRuntime.SITE, deleteAfterUpload = true)

        assertEquals(RunOutcome.SUCCESS, runner.run("task-d96", 0))

        assertEquals("keep promised at confirmation time", 0, rt.deleted.size)
        assertEquals(bytes.size, rt.files[uri]!!.size)
    }

    // ---- 确认删除后，用户关闭了删除 → 尊重关闭
    @Test
    fun `task confirmed to delete keeps the original when the user turns the switch off before it runs`() = runBlocking {
        setUpClip()
        dao.put(row(policy = true))
        rt.settingsState = UploadSettings(enabled = true, serverUrl = FakeUploadRuntime.SITE, deleteAfterUpload = false)

        assertEquals(RunOutcome.SUCCESS, runner.run("task-d96", 0))

        assertEquals("user turned deletion off", 0, rt.deleted.size)
    }

    // ---- 历史任务（列为 null）：即使全局开着也保留原件，不改成自动删除
    @Test
    fun `legacy task without a recorded decision never deletes the original`() = runBlocking {
        setUpClip()
        dao.put(row(policy = null))
        rt.settingsState = UploadSettings(enabled = true, serverUrl = FakeUploadRuntime.SITE, deleteAfterUpload = true)

        assertEquals(RunOutcome.SUCCESS, runner.run("task-d96", 0))

        assertEquals(0, rt.deleted.size)
        assertNull(dao.byId("task-d96")!!.deleteOriginalOnSuccess)
    }

    // ---- 上传失败：不删
    @Test
    fun `failed upload never deletes the original`() = runBlocking {
        setUpClip()
        dao.put(row(policy = true))
        rt.settingsState = UploadSettings(enabled = true, serverUrl = FakeUploadRuntime.SITE, deleteAfterUpload = true)
        rt.client.onUpload = { throw FakeUploadRuntime.networkDown() }

        assertEquals(RunOutcome.RETRY, runner.run("task-d96", 0))

        assertEquals(0, rt.deleted.size)
        assertEquals(UploadTaskEntity.STATE_RETRY_WAIT, dao.byId("task-d96")!!.state)
    }

    // ---- 认证拒绝：不删
    @Test
    fun `auth rejection keeps the original`() = runBlocking {
        setUpClip()
        dao.put(row(policy = true))
        rt.settingsState = UploadSettings(enabled = true, serverUrl = FakeUploadRuntime.SITE, deleteAfterUpload = true)
        rt.client.onUpload = { throw FakeUploadRuntime.authRejected() }

        runner.run("task-d96", 0)

        assertEquals(0, rt.deleted.size)
    }

    // ---- 弱确认结案（同名同大小已在远端）：不删
    @Test
    fun `weak confirm completion never deletes the original`() = runBlocking {
        setUpClip()
        dao.put(row(policy = true))
        rt.settingsState = UploadSettings(enabled = true, serverUrl = FakeUploadRuntime.SITE, deleteAfterUpload = true)
        val name = dao.byId("task-d96")!!.fileName
        rt.client.onUpload = { throw FakeUploadRuntime.weakConfirm() }
        rt.client.onList = { _, pageSize ->
            com.highlightrecorder.upload.protocol.ListResult(
                listOf(FakeUploadRuntime.remote(name, bytes.size.toLong(), "srv-1")), pageSize,
            )
        }

        assertEquals(RunOutcome.SUCCESS, runner.run("task-d96", 0))

        assertEquals(0, rt.deleted.size)
    }

    // ---- 目标不明（已换绑）：零 HTTP、不删
    @Test
    fun `target change sends nothing and keeps the original`() = runBlocking {
        setUpClip()
        dao.put(row(policy = true))
        rt.settingsState = UploadSettings(enabled = true, serverUrl = FakeUploadRuntime.SITE, deleteAfterUpload = true)
        rt.pair(FakeUploadRuntime.TARGET_B)

        runner.run("task-d96", 0)

        assertEquals(0, rt.client.uploads.size)
        assertEquals(0, rt.deleted.size)
    }

    // ---- 断网排队：第一次失败不删；恢复后重试成功才按任务级决定删除，且只删一次、只传成功一次
    @Test
    fun `offline queue then recovery deletes only after the successful retry`() = runBlocking {
        setUpClip()
        dao.put(row(policy = true))
        rt.settingsState = UploadSettings(enabled = true, serverUrl = FakeUploadRuntime.SITE, deleteAfterUpload = true)
        rt.client.onUpload = { throw FakeUploadRuntime.networkDown() }
        assertEquals(RunOutcome.RETRY, runner.run("task-d96", 0))
        assertEquals("nothing deleted while offline", 0, rt.deleted.size)

        // 恢复联网（重试时刻已到）
        rt.client.onUpload = { "file-recovered" }
        rt.clock = rt.clock + 10 * 60_000L
        assertEquals(RunOutcome.SUCCESS, runner.run("task-d96", 1))

        assertEquals(listOf(uri), rt.deleted)
        assertEquals("one failed attempt + one successful attempt", 2, rt.client.uploads.size)
    }

    // ---- 自动任务：入队时开关是开 → 记删除；之后关掉 → 执行时不删
    @Test
    fun `automatic task snapshots the switch at enqueue and respects a later switch off`() = runBlocking {
        setUpClip()
        rt.settingsState = UploadSettings(enabled = true, serverUrl = FakeUploadRuntime.SITE, deleteAfterUpload = true)
        val coordinator = QueueCoordinator(rt)
        coordinator.onClipSaved(SavedClip(contentUri = uri, sizeBytes = bytes.size.toLong(), durationMs = 15_000L))
        val task = dao.pending().single()
        assertEquals(true, task.deleteOriginalOnSuccess)

        rt.settingsState = rt.settingsState.copy(deleteAfterUpload = false)
        assertEquals(RunOutcome.SUCCESS, runner.run(task.clientUploadId, 0))

        assertEquals(0, rt.deleted.size)
    }

    // ---- 自动任务：入队时开关是关 → 记保留；之后打开 → 旧任务不删
    @Test
    fun `automatic task enqueued while the switch was off is not deleted by a later switch on`() = runBlocking {
        setUpClip()
        rt.settingsState = UploadSettings(enabled = true, serverUrl = FakeUploadRuntime.SITE, deleteAfterUpload = false)
        QueueCoordinator(rt).onClipSaved(SavedClip(contentUri = uri, sizeBytes = bytes.size.toLong(), durationMs = 15_000L))
        val task = dao.pending().single()
        assertEquals(false, task.deleteOriginalOnSuccess)

        rt.settingsState = rt.settingsState.copy(deleteAfterUpload = true)
        assertEquals(RunOutcome.SUCCESS, runner.run(task.clientUploadId, 0))

        assertEquals(0, rt.deleted.size)
    }

    // ---- 手动任务：请求里的「确认删除」原样持久化；未勾选时为 false
    @Test
    fun `manual request persists the per batch decision`() = runBlocking {
        setUpClip()
        val uri2 = "content://media/external/video/media/d96-2"
        rt.putClip(uri2, ByteArray(1800) { (it * 5 % 256).toByte() })
        val service = ManualUploadService(rt)
        val confirmed = ConfirmedUploadTarget.of(FakeUploadRuntime.TARGET_A)

        val keep = service.enqueue(
            ManualUploadRequest(uri, "a.mp4", bytes.size.toLong(), 15_000L, null, confirmed),
        )
        val del = service.enqueue(
            ManualUploadRequest(
                uri2, "b.mp4", 1800L, 15_000L, null, confirmed,
                deleteOriginalOnSuccess = true,
            ),
        )

        assertTrue(keep is ManualUploadOutcome.Queued)
        assertTrue(del is ManualUploadOutcome.Queued)
        assertFalse(dao.byId((keep as ManualUploadOutcome.Queued).clientUploadId)!!.deleteOriginalOnSuccess!!)
        assertTrue(dao.byId((del as ManualUploadOutcome.Queued).clientUploadId)!!.deleteOriginalOnSuccess!!)
    }

    // ---- 弱确认换名重传：新行沿用原任务的原件去向，不会升级成删除
    @Test
    fun `rename and retry carries the original decision across identity change`() = runBlocking {
        setUpClip()
        dao.put(row(policy = false))
        rt.settingsState = UploadSettings(enabled = true, serverUrl = FakeUploadRuntime.SITE, deleteAfterUpload = true)
        // 同名异物（远端同名但大小不同）→ 有界换名重传，生成新 id 的行
        val name = dao.byId("task-d96")!!.fileName
        rt.client.onUpload = { throw FakeUploadRuntime.weakConfirm() }
        rt.client.onList = { _, pageSize ->
            com.highlightrecorder.upload.protocol.ListResult(
                listOf(FakeUploadRuntime.remote(name, 1L, "srv-other")), pageSize,
            )
        }

        assertEquals(RunOutcome.SUCCESS, runner.run("task-d96", 0))

        val renamed = dao.rows.values.single()
        assertTrue(renamed.clientUploadId.startsWith("task-d96-"))
        assertEquals("decision carried over, never upgraded to delete", false, renamed.deleteOriginalOnSuccess)
        assertEquals(0, rt.deleted.size)
    }

    // ---- D-97：上传进行中把全局删除关掉（字节传完到返回成功之间，或等云盘文件 ID 时）
    //
    // D-96 只覆盖了「任务开始执行前关掉」。设置页可以在上传期间独立写入关闭，
    // 上传结束后的删除决策必须以当时最新持久化的设置为准。

    /** 用户在设置页把「上传成功后删除本地原件」关掉并已写入。 */
    private fun turnDeleteOff() {
        val s = rt.settingsState
        check(s.deleteAfterUpload) { "precondition: delete switch is on" }
        rt.settingsState = s.copy(deleteAfterUpload = false)
    }

    private fun deleteOn() {
        rt.settingsState = UploadSettings(enabled = true, serverUrl = FakeUploadRuntime.SITE, deleteAfterUpload = true)
    }

    private suspend fun assertUploadedOnceAndOriginalKept(taskId: String) {
        assertEquals(UploadTaskEntity.STATE_DONE, dao.byId(taskId)!!.state)
        assertEquals("uploaded exactly once", 1, rt.client.uploads.size)
        assertEquals("deleteOriginal must not be called", 0, rt.deleted.size)
        assertTrue("original bytes unchanged", bytes.contentEquals(rt.files[uri]))
        assertFalse("switch is off at the end", rt.settingsState.deleteAfterUpload)
    }

    @Test
    fun `switching delete off while the upload is in flight keeps the original`() = runBlocking {
        setUpClip()
        dao.put(row(policy = true))
        deleteOn()
        rt.client.onUpload = { call ->
            turnDeleteOff()
            "file-" + call.fileName
        }

        assertEquals(RunOutcome.SUCCESS, runner.run("task-d96", 0))

        assertUploadedOnceAndOriginalKept("task-d96")
    }

    @Test
    fun `switching delete off while waiting for the file id keeps the original`() = runBlocking {
        setUpClip()
        dao.put(row(policy = true))
        deleteOn()
        rt.client.onResolve = { _, name ->
            turnDeleteOff()
            "file-$name"
        }

        assertEquals(RunOutcome.SUCCESS, runner.run("task-d96", 0))

        assertUploadedOnceAndOriginalKept("task-d96")
    }

    @Test
    fun `automatic upload keeps the original when delete is switched off in flight`() = runBlocking {
        setUpClip()
        deleteOn()
        QueueCoordinator(rt).onClipSaved(SavedClip(contentUri = uri, sizeBytes = bytes.size.toLong(), durationMs = 15_000L))
        val task = dao.pending().single()
        assertEquals(true, task.deleteOriginalOnSuccess)
        rt.client.onUpload = { call ->
            turnDeleteOff()
            "file-" + call.fileName
        }

        assertEquals(RunOutcome.SUCCESS, runner.run(task.clientUploadId, 0))

        assertUploadedOnceAndOriginalKept(task.clientUploadId)
    }

    @Test
    fun `automatic upload keeps the original when delete is switched off while waiting for the file id`() = runBlocking {
        setUpClip()
        deleteOn()
        QueueCoordinator(rt).onClipSaved(SavedClip(contentUri = uri, sizeBytes = bytes.size.toLong(), durationMs = 15_000L))
        val task = dao.pending().single()
        rt.client.onResolve = { _, name ->
            turnDeleteOff()
            "file-$name"
        }

        assertEquals(RunOutcome.SUCCESS, runner.run(task.clientUploadId, 0))

        assertUploadedOnceAndOriginalKept(task.clientUploadId)
    }

    // ---- 对照：全程开着 → 仍然只删一次，并如实记录
    @Test
    fun `switch left on throughout still removes the original once and says so`() = runBlocking {
        setUpClip()
        dao.put(row(policy = true))
        deleteOn()

        assertEquals(RunOutcome.SUCCESS, runner.run("task-d96", 0))

        assertEquals(UploadTaskEntity.STATE_DONE, dao.byId("task-d96")!!.state)
        assertEquals(1, rt.client.uploads.size)
        assertEquals(listOf(uri), rt.deleted)
        assertNull("original is gone", rt.files[uri])
        assertTrue(rt.logs.any { it.startsWith("原件已删除") })
        assertFalse(rt.logs.any { it.contains("原件保留") || it.contains("原件未删除") })
    }

    // ---- 执行开始时已经关闭：即使上传期间又打开，也不回头看（保留 D-96 的开始前保护）
    @Test
    fun `a task that started with the switch off stays protected even if it is turned back on in flight`() = runBlocking {
        setUpClip()
        dao.put(row(policy = true))
        rt.settingsState = UploadSettings(enabled = true, serverUrl = FakeUploadRuntime.SITE, deleteAfterUpload = false)
        rt.client.onUpload = { call ->
            rt.settingsState = rt.settingsState.copy(deleteAfterUpload = true)
            "file-" + call.fileName
        }

        assertEquals(RunOutcome.SUCCESS, runner.run("task-d96", 0))

        assertEquals(UploadTaskEntity.STATE_DONE, dao.byId("task-d96")!!.state)
        assertEquals(1, rt.client.uploads.size)
        assertEquals(0, rt.deleted.size)
        assertTrue(bytes.contentEquals(rt.files[uri]))
    }

    // ---- 上传成功后清理出问题：任务保持 DONE、只传一次、原件保留、日志不虚报「已删除」
    //
    // 第 1 次读设置发生在执行开始，第 2 次在上传与文件 ID 查询结束之后。
    private suspend fun assertCleanupFailureIsHarmless(taskId: String, expectedLog: String) {
        assertEquals(UploadTaskEntity.STATE_DONE, dao.byId(taskId)!!.state)
        assertEquals(1, rt.client.uploads.size)
        assertTrue("original bytes unchanged", bytes.contentEquals(rt.files[uri]))
        assertTrue("reason is logged: $expectedLog", rt.logs.any { it.contains(expectedLog) })
        assertFalse("never claims the original was deleted", rt.logs.any { it.startsWith("原件已删除") })
        // 旧 WorkRequest 再驱动同一条任务：直接成功，不会重传
        assertEquals(RunOutcome.SUCCESS, runner.run(taskId, 0))
        assertEquals("still exactly one upload", 1, rt.client.uploads.size)
        assertEquals(UploadTaskEntity.STATE_DONE, dao.byId(taskId)!!.state)
    }

    @Test
    fun `settings re-read failure after the upload keeps the original and the done task`() = runBlocking {
        setUpClip()
        dao.put(row(policy = true))
        deleteOn()
        rt.onSettingsCall = { call -> if (call >= 2) throw IOException("settings unreadable (test)") else null }

        assertEquals(RunOutcome.SUCCESS, runner.run("task-d96", 0))

        assertCleanupFailureIsHarmless("task-d96", "上传后读取设置失败")
        assertEquals(0, rt.deleted.size)
    }

    @Test
    fun `delete failure after the upload keeps the original and the done task`() = runBlocking {
        setUpClip()
        dao.put(row(policy = true))
        deleteOn()
        rt.onDeleteOriginal = { throw IOException("delete failed (test)") }

        assertEquals(RunOutcome.SUCCESS, runner.run("task-d96", 0))

        assertCleanupFailureIsHarmless("task-d96", "删除失败")
    }

    @Test
    fun `a delete that affects zero rows is reported as not deleted`() = runBlocking {
        setUpClip()
        dao.put(row(policy = true))
        deleteOn()
        rt.onDeleteOriginal = { 0 }

        assertEquals(RunOutcome.SUCCESS, runner.run("task-d96", 0))

        assertEquals("the delete was attempted", 1, rt.deleted.size)
        assertCleanupFailureIsHarmless("task-d96", "影响行数为 0")
    }

    @Test
    fun `cancellation during the post-upload settings read keeps the original and never requeues the done task`() = runBlocking {
        setUpClip()
        dao.put(row(policy = true))
        deleteOn()
        rt.onSettingsCall = { call -> if (call >= 2) throw CancellationException("worker stopped (test)") else null }

        val thrown = runCatching { runner.run("task-d96", 0) }.exceptionOrNull()
        assertTrue(thrown is CancellationException)

        assertCleanupFailureIsHarmless("task-d96", "清理前任务被取消")
        assertEquals(0, rt.deleted.size)
    }

    @Test
    fun `cancellation after the settings read still keeps the original`() = runBlocking {
        setUpClip()
        dao.put(row(policy = true))
        deleteOn()
        rt.onSettingsCall = { call ->
            if (call >= 2) currentCoroutineContext()[Job]?.cancel(CancellationException("worker stopped (test)"))
            null
        }

        // 替身里没有真正的挂起点：让任务先同步跑起来，取消只由上面第 2 次读设置时的接缝触发
        val job = launch(start = CoroutineStart.UNDISPATCHED) { runner.run("task-d96", 0) }
        job.join()

        assertTrue(job.isCancelled)
        assertCleanupFailureIsHarmless("task-d96", "清理前任务被取消")
        assertEquals(0, rt.deleted.size)
    }
}

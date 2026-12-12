package com.highlightrecorder.upload

import com.highlightrecorder.upload.db.UploadTaskEntity
import com.highlightrecorder.upload.testing.FakeUploadRuntime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D-96：原件去向的任务级承诺（只用内存替身与合成字节，不碰任何真实文件）。
 *
 * 删除本机原件必须同时满足：
 *  1. 这条任务入队时用户明确确认过删除（deleteOriginalOnSuccess == true）；
 *  2. 执行成功那一刻全局「上传成功后删除本地原件」仍然开着。
 * 确认时保留的任务、历史任务（列为 null）、失败、弱确认结案，一律不删。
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
}

package com.highlightrecorder.upload

import com.highlightrecorder.upload.db.UploadTaskEntity
import com.highlightrecorder.upload.testing.FakeUploadRuntime
import com.highlightrecorder.upload.testing.InMemoryUploadTaskDao
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.TimeZone

/**
 * 片库手动上传的**行为**测试:驱动真实的 [ManualUploadService] + 真实的
 * [UploadTaskRepository](内存 DAO),统计入库行与排队次数。
 *
 * 覆盖:用户确认的目标在入队临界区内重比对;原片时间/入队时间/重试时间分离;
 * 同目标同源去重且不用 REPLACE;手动与自动任务交错不互相覆盖;跨午夜、重启、
 * 同片再点保留既有任务 id。
 */
class ManualUploadServiceTest {

    private lateinit var tz: TimeZone
    private lateinit var rt: FakeUploadRuntime
    private lateinit var dao: InMemoryUploadTaskDao
    private lateinit var service: ManualUploadService

    @Before
    fun setUp() {
        tz = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        dao = InMemoryUploadTaskDao()
        rt = FakeUploadRuntime(dao)
        service = ManualUploadService(rt)
        rt.clock = T_NOON_DAY1
    }

    @After
    fun tearDown() {
        TimeZone.setDefault(tz)
    }

    private fun request(
        uri: String = CLIP_1,
        clipTime: Long? = null,
        confirmed: ConfirmedUploadTarget = ConfirmedUploadTarget.of(FakeUploadRuntime.TARGET_A),
    ) = ManualUploadRequest(
        contentUri = uri,
        displayName = "clip.mp4",
        sizeBytes = rt.files[uri]!!.size.toLong(),
        durationMs = 15_000L,
        clipRecordedAtMs = clipTime,
        confirmed = confirmed,
    )

    // ---- 1. 正常:确认目标 = 当前绑定 -> 建一条手动任务并排队一次,字段完整
    @Test
    fun `confirmed target equals current binding creates one manual task and enqueues once`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        rt.putClip(CLIP_1, BYTES_1)

        val outcome = service.enqueue(request(clipTime = T_NOON_DAY1 - 60_000L))

        val queued = outcome as ManualUploadOutcome.Queued
        assertEquals("exactly one row", 1, dao.rows.size)
        val row = dao.rows.values.single()
        assertEquals(queued.clientUploadId, row.clientUploadId)
        assertTrue("manual flag", row.manual)
        assertEquals(UploadTaskEntity.STATE_QUEUED, row.state)
        assertNull(row.hold)
        assertEquals("target snapshot = confirmed target", FakeUploadRuntime.TARGET_A.base, row.targetBase)
        assertEquals(FakeUploadRuntime.TARGET_A.id, row.targetId)
        assertEquals("enqueued exactly once", 1, rt.scheduler.count(row.clientUploadId))
        assertEquals("hash computed outside the lock, once", 1, rt.shaCalls)
        assertEquals("original untouched", 0, rt.deleted.size)
    }

    // ---- 2. 原片时间 / 入队时间分离;缺元数据时明确标注回退
    @Test
    fun `recordedAt comes from clip metadata and createdAt is the enqueue moment`() = runBlocking {
        rt.pair()
        rt.putClip(CLIP_1, BYTES_1)
        val clipTime = T_NOON_DAY1 - 3 * 86_400_000L // 原片是三天前(2027-01-12)存的

        service.enqueue(request(clipTime = clipTime))

        val row = dao.rows.values.single()
        assertEquals("recordedAt = 原片时间,不是点击时刻", clipTime, row.recordedAt)
        assertEquals("createdAt = 入队时刻", T_NOON_DAY1, row.createdAt)
        assertEquals(UploadTaskEntity.RECORDED_FROM_CLIP_METADATA, row.recordedAtSource)
        assertEquals("file name carries the clip date (yyyyMMdd_HHmmss)", "replay-20270112_080000", row.fileName.substring(0, "replay-20270112_080000".length))
    }

    @Test
    fun `missing clip metadata falls back to enqueue time and is flagged`() = runBlocking {
        rt.pair()
        rt.putClip(CLIP_1, BYTES_1)

        service.enqueue(request(clipTime = null))

        val row = dao.rows.values.single()
        assertEquals(T_NOON_DAY1, row.recordedAt)
        assertEquals(UploadTaskEntity.RECORDED_FROM_ENQUEUE_FALLBACK, row.recordedAtSource)
    }

    // ---- 3. 弹窗后换绑:确认的是 A,当前已是 B -> 不向 B 建任务
    @Test
    fun `rebinding after the dialog does not create a task for the new target`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        rt.putClip(CLIP_1, BYTES_1)
        val confirmedA = request() // 用户看到 A
        rt.pair(FakeUploadRuntime.TARGET_B) // 弹窗之后换绑

        val outcome = service.enqueue(confirmedA)

        val rejected = outcome as ManualUploadOutcome.Rejected
        assertEquals(ManualUploadReject.TARGET_CHANGED, rejected.reason)
        assertEquals("no task created", 0, dao.rows.size)
        assertEquals("nothing enqueued", 0, rt.scheduler.enqueued.size)
    }

    // ---- 4. 同名不同站:目标 id 相同、站点不同 -> 拒绝
    @Test
    fun `same target id on a different site is rejected`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        rt.putClip(CLIP_1, BYTES_1)
        val confirmedA = request()
        rt.pair(FakeUploadRuntime.TARGET_A_OTHER_SITE)

        val outcome = service.enqueue(confirmedA)

        assertEquals(ManualUploadReject.TARGET_CHANGED, (outcome as ManualUploadOutcome.Rejected).reason)
        assertEquals(0, dao.rows.size)
        assertEquals(0, rt.scheduler.enqueued.size)
    }

    // ---- 5. 解绑:区分「未绑定」与「配对记录不可用」
    @Test
    fun `unpaired device is told to pair and nothing is sent`() = runBlocking {
        rt.unpair(clearRecord = true)
        rt.putClip(CLIP_1, BYTES_1)

        val outcome = service.enqueue(request())

        assertEquals(ManualUploadReject.NOT_PAIRED, (outcome as ManualUploadOutcome.Rejected).reason)
        assertEquals(0, dao.rows.size)
    }

    @Test
    fun `credential record without a trusted target is reported separately from unpaired`() = runBlocking {
        rt.credentialRecord = true // 旧 token 记录还在,但没有可信目标
        rt.unpair(clearRecord = false)
        rt.putClip(CLIP_1, BYTES_1)

        val outcome = service.enqueue(request())

        assertEquals(ManualUploadReject.TARGET_UNUSABLE, (outcome as ManualUploadOutcome.Rejected).reason)
        assertEquals(0, dao.rows.size)
    }

    // ---- 6. 同目标同源去重:已传 A 再传 A -> 「已上传过」,不新建;A 的 DONE 行不被改写
    @Test
    fun `same content already uploaded to the confirmed target is not enqueued again`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        rt.putClip(CLIP_1, BYTES_1)
        val first = service.enqueue(request()) as ManualUploadOutcome.Queued
        val doneRow = dao.rows.values.single().copy(
            state = UploadTaskEntity.STATE_DONE,
            serverFileId = "srv-1",
            uploadedBytes = BYTES_1.size.toLong(),
            manual = false, // 假设它是自动任务完成的
        )
        dao.put(doneRow)

        val again = service.enqueue(request())

        assertEquals(ManualUploadOutcome.AlreadyDone(first.clientUploadId), again)
        assertEquals("still one row", 1, dao.rows.size)
        val row = dao.rows.values.single()
        assertEquals(UploadTaskEntity.STATE_DONE, row.state)
        assertEquals("serverFileId untouched", "srv-1", row.serverFileId)
        assertEquals("manual flag untouched", false, row.manual)
        assertEquals("no second enqueue", 1, rt.scheduler.enqueued.size)
    }

    // ---- 7. 同目标已有未完成任务(含进度) -> 「已在队列」,行原样保留
    @Test
    fun `same content already tracked on the confirmed target keeps its progress and identity`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        rt.putClip(CLIP_1, BYTES_1)
        val first = service.enqueue(request()) as ManualUploadOutcome.Queued
        dao.put(dao.rows.values.single().copy(state = UploadTaskEntity.STATE_RETRY_WAIT, uploadedBytes = 1234, uploadedParts = 1))

        val again = service.enqueue(request())

        assertEquals(ManualUploadOutcome.AlreadyTracked(first.clientUploadId, UploadTaskEntity.STATE_RETRY_WAIT), again)
        assertEquals(1, dao.rows.size)
        assertEquals("progress preserved", 1234L, dao.rows.values.single().uploadedBytes)
        assertEquals(1, rt.scheduler.enqueued.size)
    }

    // ---- 8. 已传 A,用户确认 B -> 新建到 B 的任务(不同 id),A 的 DONE 行原样保留
    @Test
    fun `uploading the same content to a different confirmed target creates a separate task and leaves the old one intact`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        rt.putClip(CLIP_1, BYTES_1)
        val toA = service.enqueue(request()) as ManualUploadOutcome.Queued
        dao.put(dao.rows.values.single().copy(state = UploadTaskEntity.STATE_DONE, serverFileId = "srv-A", uploadedBytes = 99))
        val rowABefore = dao.rows.values.single()

        rt.pair(FakeUploadRuntime.TARGET_B)
        val toB = service.enqueue(request(confirmed = ConfirmedUploadTarget.of(FakeUploadRuntime.TARGET_B)))

        val queuedB = toB as ManualUploadOutcome.Queued
        assertNotEquals("different upload id", toA.clientUploadId, queuedB.clientUploadId)
        assertEquals("B reported that the content already went elsewhere", 1, queuedB.otherTargetTaskCount)
        assertEquals(2, dao.rows.size)
        assertEquals("A row byte-for-byte unchanged", rowABefore, dao.byId(toA.clientUploadId))
        val rowB = dao.byId(queuedB.clientUploadId)!!
        assertEquals(FakeUploadRuntime.TARGET_B.id, rowB.targetId)
        assertTrue(rowB.manual)
        assertEquals(1, rt.scheduler.count(queuedB.clientUploadId))
        // 再点一次 B:幂等,不重复
        assertEquals(ManualUploadOutcome.AlreadyTracked(queuedB.clientUploadId, UploadTaskEntity.STATE_QUEUED), service.enqueue(request(confirmed = ConfirmedUploadTarget.of(FakeUploadRuntime.TARGET_B))))
        assertEquals(2, dao.rows.size)
        assertEquals(1, rt.scheduler.count(queuedB.clientUploadId))
    }

    // ---- 9. 手动与自动交错:自动任务(同内容同目标)在重试中 -> 手动不改写它
    @Test
    fun `manual enqueue never overwrites an automatic task for the same content and target`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        rt.putClip(CLIP_1, BYTES_1)
        val clipTime = T_NOON_DAY1 - 10_000L
        val autoId = UploadIds.stableUploadId(7L, sha256OfBytes(BYTES_1), clipTime)
        val autoRow = UploadTaskEntity(
            clientUploadId = autoId,
            contentUri = CLIP_1,
            fileName = "replay-auto.mp4",
            mimeType = "video/mp4",
            sizeBytes = BYTES_1.size.toLong(),
            sha256 = sha256OfBytes(BYTES_1),
            recordedAt = clipTime,
            state = UploadTaskEntity.STATE_RETRY_WAIT,
            uploadedBytes = 4096,
            uploadedParts = 2,
            retryCount = 3,
            nextRetryAt = T_NOON_DAY1 + 30_000L,
            targetBase = FakeUploadRuntime.TARGET_A.base,
            targetId = FakeUploadRuntime.TARGET_A.id,
            targetLabel = FakeUploadRuntime.TARGET_A.label,
            manual = false,
            createdAt = clipTime,
            updatedAt = clipTime,
        )
        dao.put(autoRow)
        val before = dao.rows.values.single()

        val outcome = service.enqueue(request(clipTime = clipTime))

        assertEquals("same id as the automatic task would have", autoId, (outcome as ManualUploadOutcome.AlreadyTracked).clientUploadId)
        assertEquals("automatic row untouched (state, progress, retries, manual=false)", before, dao.rows.values.single())
        assertEquals("no extra enqueue", 0, rt.scheduler.enqueued.size)
    }

    @Test
    fun `automatic task for the same content on another target is not reused for the confirmed target`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        rt.putClip(CLIP_1, BYTES_1)
        val clipTime = T_NOON_DAY1 - 10_000L
        val autoId = UploadIds.stableUploadId(7L, sha256OfBytes(BYTES_1), clipTime)
        dao.put(
            UploadTaskEntity(
                clientUploadId = autoId, contentUri = CLIP_1, fileName = "replay-auto.mp4", mimeType = "video/mp4",
                sizeBytes = BYTES_1.size.toLong(), sha256 = sha256OfBytes(BYTES_1), recordedAt = clipTime,
                state = UploadTaskEntity.STATE_DONE, serverFileId = "srv-A",
                targetBase = FakeUploadRuntime.TARGET_A.base, targetId = FakeUploadRuntime.TARGET_A.id,
                manual = false, createdAt = clipTime, updatedAt = clipTime,
            ),
        )
        val before = dao.rows.values.single()
        rt.pair(FakeUploadRuntime.TARGET_B)

        val outcome = service.enqueue(request(clipTime = clipTime, confirmed = ConfirmedUploadTarget.of(FakeUploadRuntime.TARGET_B)))

        val queued = outcome as ManualUploadOutcome.Queued
        assertNotEquals(autoId, queued.clientUploadId)
        assertEquals("A's automatic row untouched", before, dao.byId(autoId))
        assertEquals("not shown as 'already uploaded' for B", FakeUploadRuntime.TARGET_B.id, dao.byId(queued.clientUploadId)!!.targetId)
    }

    // ---- 10. 跨午夜:原片昨天 23:59:30 存的,今天 00:00:10 点上传 -> id 与保存当天自动任务一致
    @Test
    fun `clip saved before midnight and uploaded after midnight keeps the save-day task id`() = runBlocking {
        rt.pair()
        rt.putClip(CLIP_1, BYTES_1)
        val beforeMidnight = T_MIDNIGHT_DAY2 - 30_000L
        rt.clock = T_MIDNIGHT_DAY2 + 10_000L
        val autoIdSameDay = UploadIds.stableUploadId(7L, sha256OfBytes(BYTES_1), beforeMidnight)

        val outcome = service.enqueue(request(clipTime = beforeMidnight)) as ManualUploadOutcome.Queued

        assertEquals(autoIdSameDay, outcome.clientUploadId)
        assertEquals(beforeMidnight, dao.rows.values.single().recordedAt)
        assertEquals(T_MIDNIGHT_DAY2 + 10_000L, dao.rows.values.single().createdAt)
    }

    // ---- 11. 重启后同片再点:新仓库实例(同一份数据) -> 不新建、不再排队,保留既有 id
    @Test
    fun `after restart the same clip is recognised by the persisted row and keeps its id`() = runBlocking {
        rt.pair()
        rt.putClip(CLIP_1, BYTES_1)
        val first = service.enqueue(request(clipTime = T_NOON_DAY1 - 5_000L)) as ManualUploadOutcome.Queued

        // 「进程重启」:队列数据保留,新建仓库与服务实例
        val restartedDao = InMemoryUploadTaskDao()
        dao.rows.forEach { (k, v) -> restartedDao.rows[k] = v }
        val rt2 = FakeUploadRuntime(restartedDao).also {
            it.pair()
            it.putClip(CLIP_1, BYTES_1)
            it.clock = rt.clock + 2 * 86_400_000L // 两天后再点
        }
        val second = ManualUploadService(rt2).enqueue(request(clipTime = T_NOON_DAY1 - 5_000L))

        assertEquals("same content, same target, across days", ManualUploadOutcome.AlreadyTracked(first.clientUploadId, UploadTaskEntity.STATE_QUEUED), second)
        assertEquals(1, restartedDao.rows.size)
        assertEquals(0, rt2.scheduler.enqueued.size)
    }

    // ---- 12. 多选中途换绑:已入队的仍指向 A,其余拒绝,不静默转向 B
    @Test
    fun `batch interrupted by rebinding keeps queued items on A and rejects the rest`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        rt.putClip(CLIP_1, BYTES_1)
        rt.putClip(CLIP_2, BYTES_2)
        rt.putClip(CLIP_3, BYTES_3)
        val confirmed = ConfirmedUploadTarget.of(FakeUploadRuntime.TARGET_A)
        val r1 = service.enqueue(request(CLIP_1, confirmed = confirmed)) as ManualUploadOutcome.Queued
        rt.pair(FakeUploadRuntime.TARGET_B) // 第一段入队之后换绑

        val r2 = service.enqueue(request(CLIP_2, confirmed = confirmed))
        val r3 = service.enqueue(request(CLIP_3, confirmed = confirmed))

        assertEquals(ManualUploadReject.TARGET_CHANGED, (r2 as ManualUploadOutcome.Rejected).reason)
        assertEquals(ManualUploadReject.TARGET_CHANGED, (r3 as ManualUploadOutcome.Rejected).reason)
        assertEquals("only the first clip has a row", 1, dao.rows.size)
        assertEquals("it points to A", FakeUploadRuntime.TARGET_A.id, dao.rows.values.single().targetId)
        assertEquals(1, rt.scheduler.enqueued.size)
        assertEquals(r1.clientUploadId, rt.scheduler.enqueued.single().first)
    }

    // ---- 13. 并发点击同一段:只建一个任务、只排一次队
    @Test
    fun `concurrent clicks on the same clip create one task and enqueue once`() = runBlocking {
        rt.pair()
        rt.putClip(CLIP_1, BYTES_1)
        rt.shaDelayMs = 30 // 哈希期间第二次点击到达

        val results = (1..4).map { async { service.enqueue(request()) } }.awaitAll()

        assertEquals(1, results.count { it is ManualUploadOutcome.Queued })
        assertEquals(3, results.count { it is ManualUploadOutcome.AlreadyTracked })
        assertEquals(1, dao.rows.size)
        assertEquals(1, rt.scheduler.enqueued.size)
    }

    // ---- 14. 原片读不到:失败且不建任务
    @Test
    fun `unreadable clip fails without creating a task`() = runBlocking {
        rt.pair()
        rt.files["content://missing"] = ByteArray(0)
        val bad = ManualUploadRequest("content://gone", "gone.mp4", 10L, null, null, ConfirmedUploadTarget.of(FakeUploadRuntime.TARGET_A))

        val outcome = service.enqueue(bad)

        assertTrue(outcome is ManualUploadOutcome.Failed)
        assertEquals(0, dao.rows.size)
        assertEquals(0, rt.scheduler.enqueued.size)
        assertNotNull((outcome as ManualUploadOutcome.Failed).message)
    }

    @Test
    fun `target is checked before reading the clip`() = runBlocking {
        rt.pair(FakeUploadRuntime.TARGET_A)
        rt.putClip(CLIP_1, BYTES_1)
        val confirmedA = request()
        rt.pair(FakeUploadRuntime.TARGET_B)

        service.enqueue(confirmedA)

        assertEquals("no hashing for a target that no longer matches", 0, rt.shaCalls)
        assertFalse(dao.rows.isNotEmpty())
    }

    companion object {
        const val CLIP_1 = "content://media/external/video/media/1"
        const val CLIP_2 = "content://media/external/video/media/2"
        const val CLIP_3 = "content://media/external/video/media/3"
        val BYTES_1 = ByteArray(4096) { (it % 251).toByte() }
        val BYTES_2 = ByteArray(2048) { (it % 241).toByte() }
        val BYTES_3 = ByteArray(1024) { (it % 233).toByte() }

        /** 2027-01-15 08:00:00 UTC(两个时点都在 UTC 整日之内,与设备时区无关) */
        const val T_NOON_DAY1 = 1_800_000_000_000L
        /** 2027-01-16 00:00:00 UTC = 1_800_000_000_000(当日 08:00 UTC)之后的下一个整日 */
        const val T_MIDNIGHT_DAY2 = 1_800_144_000_000L

        fun sha256OfBytes(bytes: ByteArray): String {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            return md.digest(bytes).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        }
    }
}

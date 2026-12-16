package com.highlightrecorder.ui

import com.highlightrecorder.data.AudioSource
import com.highlightrecorder.upload.UploadSettings
import com.highlightrecorder.upload.UploadTarget
import com.highlightrecorder.upload.db.UploadTaskEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D-96：首页/知情页/绑定页的说明必须来自真实设置与服务反馈，
 * 不写死「仅设备声音 / 自动上传关闭 / 仅存本机」。
 */
class RecordingNoticesTest {

    private val targetA = UploadTarget("https://drive.example.com", "v1:" + "a".repeat(64), "岗位A")
    private val targetB = UploadTarget("https://drive.example.com", "v1:" + "b".repeat(64), "岗位B")

    // ---- 声音：开始前
    @Test
    fun `planned audio line follows the selected source`() {
        assertEquals("整个屏幕 · 声音：设备声音+麦克风", plannedAudioLine(AudioSource.INTERNAL_AND_MIC, micGranted = true).single().text)
        assertEquals(1, plannedAudioLine(AudioSource.INTERNAL, micGranted = false).size)
        assertEquals("整个屏幕 · 声音：静音", plannedAudioLine(AudioSource.MUTE, micGranted = false).single().text)
    }

    @Test
    fun `missing mic permission is disclosed instead of silently recording mic`() {
        val lines = plannedAudioLine(AudioSource.INTERNAL_AND_MIC, micGranted = false)
        assertEquals(2, lines.size)
        assertTrue(lines[1].warning)
        assertTrue(lines[1].text.contains("麦克风权限未授予"))
        assertTrue(lines[1].text.contains("只录设备声音"))
    }

    // ---- 声音：录制中
    @Test
    fun `no capture feedback never claims audio was recorded`() {
        val lines = captureAudioLines(AudioSource.INTERNAL, capture = null)
        assertTrue(lines.single().warning)
        assertFalse(lines.single().text.contains("已录"))
        assertTrue(lines.single().text.contains("暂未取得"))
    }

    @Test
    fun `unavailable audio is reported as silent with the reason`() {
        val lines = captureAudioLines(
            AudioSource.INTERNAL,
            CaptureAudioState(AudioSource.INTERNAL, AudioSource.INTERNAL, effective = null, unavailableReason = "音频初始化失败: x", packetsEmitted = 0),
        )
        assertTrue(lines.single().warning)
        assertTrue(lines.single().text.startsWith("本次无声"))
        assertTrue(lines.single().text.contains("音频初始化失败"))
    }

    @Test
    fun `zero audio packets is reported as no data yet not as recorded sound`() {
        val lines = captureAudioLines(
            AudioSource.INTERNAL,
            CaptureAudioState(AudioSource.INTERNAL, AudioSource.INTERNAL, AudioSource.INTERNAL, packetsEmitted = 0),
        )
        assertTrue(lines.single().warning)
        assertTrue(lines.single().text.contains("暂未收到音频数据"))
    }

    @Test
    fun `running audio is named by the effective source`() {
        val lines = captureAudioLines(
            AudioSource.INTERNAL,
            CaptureAudioState(AudioSource.INTERNAL, AudioSource.INTERNAL, AudioSource.INTERNAL, packetsEmitted = 40),
        )
        assertEquals("本次声音：设备声音", lines.single().text)
        assertFalse(lines.single().warning)
    }

    @Test
    fun `mic permission fallback during this capture is explained and the setting change is not misreported`() {
        val lines = captureAudioLines(
            // 设置里仍是「设备声音+麦克风」，但开始时因缺权限降级为设备声音
            AudioSource.INTERNAL_AND_MIC,
            CaptureAudioState(
                settingAtStart = AudioSource.INTERNAL_AND_MIC,
                requested = AudioSource.INTERNAL,
                effective = AudioSource.INTERNAL,
                packetsEmitted = 12,
            ),
        )
        assertEquals("本次声音：设备声音", lines[0].text)
        assertEquals(2, lines.size)
        assertTrue(lines[1].warning)
        assertTrue(lines[1].text.contains("麦克风不可用"))
        // 设置没变，不应出现「下次生效」提示
        assertFalse(lines.any { it.text.contains("下次开始回录") })
    }

    @Test
    fun `mixed source degraded to mic only is explained`() {
        val lines = captureAudioLines(
            AudioSource.INTERNAL_AND_MIC,
            CaptureAudioState(AudioSource.INTERNAL_AND_MIC, AudioSource.INTERNAL_AND_MIC, AudioSource.MIC, packetsEmitted = 9),
        )
        assertEquals("本次声音：麦克风", lines[0].text)
        assertTrue(lines[1].text.contains("只录麦克风"))
    }

    @Test
    fun `changing the audio setting while recording is marked as next time`() {
        val lines = captureAudioLines(
            AudioSource.MUTE,
            CaptureAudioState(AudioSource.INTERNAL, AudioSource.INTERNAL, AudioSource.INTERNAL, packetsEmitted = 3),
        )
        assertTrue(lines.last().text.contains("下次开始回录时生效"))
        assertEquals("本次声音：设备声音", lines.first().text)
    }

    @Test
    fun `mute is stated as a setting not as a failure`() {
        val lines = captureAudioLines(
            AudioSource.MUTE,
            CaptureAudioState(AudioSource.MUTE, AudioSource.MUTE, effective = null, packetsEmitted = 0),
        )
        assertEquals("本次声音：静音（按开始时的设置不录声音）", lines.single().text)
        assertFalse(lines.single().warning)
    }

    // ---- 悬浮球提示：系统只在投屏会话期间放行，录制中与未录制不能用同一个缓存值
    @Test
    fun `overlay banner uses the live result while recording and the permission when idle`() {
        // 未录制：权限没开 → 引导去开启；用户主动隐藏 → 不打扰
        assertTrue(overlayBannerLine(recording = false, usable = false, hidden = false)!!.contains("未开启悬浮窗"))
        assertNull(overlayBannerLine(recording = false, usable = false, hidden = true))
        assertNull(overlayBannerLine(recording = false, usable = true, hidden = false))

        // 录制中服务判定画不出来：说本次怎么操作，而不是重复「未开启」
        val live = overlayBannerLine(recording = true, usable = false, hidden = false)!!
        assertTrue(live.contains("本次录制悬浮球不可用"))
        assertTrue(live.contains("本页按钮保存和停止"))
        assertTrue(overlayBannerLine(recording = true, usable = false, hidden = true)!!.contains("已在设置里隐藏"))
        assertNull(overlayBannerLine(recording = true, usable = true, hidden = false))
    }

    @Test
    fun `overlay hint under the save button follows the live result`() {
        assertNull(overlayHintLine(recording = false, usable = true, hidden = false))
        assertTrue(overlayHintLine(recording = true, usable = true, hidden = false)!!.contains("单击悬浮球保存"))
        assertTrue(overlayHintLine(recording = true, usable = false, hidden = false)!!.contains("本次录制悬浮球不可用"))
        assertTrue(overlayHintLine(recording = true, usable = false, hidden = true)!!.contains("悬浮球已隐藏"))
    }

    // ---- 上传策略
    private fun input(
        enabled: Boolean = false,
        valid: Boolean = true,
        paired: Boolean = false,
        verified: Boolean = false,
        authPaused: Int = 0,
        waiting: Int = 0,
        attention: Int = 0,
        wifi: Boolean = true,
        delete: Boolean = false,
    ) = UploadPolicyInput(
        enabled = enabled, serverUrlValid = valid, paired = paired, targetVerified = verified, targetLabel = "岗位A",
        authPausedCount = authPaused, waitingCount = waiting, attentionCount = attention,
        wifiOnly = wifi, deleteAfterUpload = delete,
    )

    @Test
    fun `confirmed but unfinished uploads are reported even when auto upload is off`() {
        val info = uploadPolicyInfo(input(enabled = false, waiting = 1))
        assertEquals(UploadPolicy.OFF, info.policy)
        assertTrue(info.unfinished!!.text.contains("1 项未完成"))
        assertTrue(info.unfinished.text.contains("等待发送 1"))
        assertFalse(info.unfinished.warning)
        assertNull("nothing pending, nothing to report", uploadPolicyInfo(input(enabled = false)).unfinished)
    }

    @Test
    fun `unbound device says earlier confirmed uploads will not be sent`() {
        val info = uploadPolicyInfo(input(enabled = true, paired = false, waiting = 1))
        assertTrue(info.unfinished!!.text.contains("未绑定期间不会发送"))
        assertTrue(info.unfinished.text.contains("等待发送 1"))
    }

    @Test
    fun `tasks needing attention are counted separately and never described as waiting`() {
        val info = uploadPolicyInfo(input(enabled = true, paired = true, verified = true, attention = 2))
        assertEquals(UploadPolicy.READY, info.policy)
        assertTrue(info.unfinished!!.text.contains("2 项需要处理"))
        assertTrue(info.unfinished.text.contains("不会自动发送"))
        assertTrue(info.unfinished.warning)

        val derived = UploadPolicyInput.of(
            UploadSettings(enabled = true), paired = true, targetVerified = true, targetLabel = null,
            tasks = listOf(
                task("content://media/1", UploadTaskEntity.STATE_UNRESOLVED),
                task("content://media/2", UploadTaskEntity.STATE_FAILED),
                task("content://media/3", UploadTaskEntity.STATE_RETRY_WAIT),
            ),
        )
        assertEquals(2, derived.attentionCount)
        assertEquals(1, derived.waitingCount)
    }

    @Test
    fun `auto upload off says clips stay local`() {
        val info = uploadPolicyInfo(input())
        assertEquals(UploadPolicy.OFF, info.policy)
        assertEquals("自动上传关闭：保存的片段只留在本机", info.headline.text)
    }

    @Test
    fun `auto upload on without binding is a warning not a claim of upload`() {
        val info = uploadPolicyInfo(input(enabled = true, paired = false))
        assertEquals(UploadPolicy.NOT_PAIRED, info.policy)
        assertTrue(info.headline.warning)
        assertTrue(info.headline.text.contains("只留在本机"))
        assertTrue(info.detail!!.text.contains("本机已有的片段不会自动上传"))
    }

    @Test
    fun `paired but unverified target blocks upload and says so`() {
        val info = uploadPolicyInfo(input(enabled = true, paired = true, verified = false))
        assertEquals(UploadPolicy.TARGET_UNVERIFIED, info.policy)
        assertTrue(info.headline.text.contains("接收位置未验证"))
    }

    @Test
    fun `auth paused tasks are reported with a count`() {
        val info = uploadPolicyInfo(input(enabled = true, paired = true, verified = true, authPaused = 2))
        assertEquals(UploadPolicy.AUTH_PAUSED, info.policy)
        assertTrue(info.headline.text.contains("2 项"))
    }

    @Test
    fun `paused tasks never hide where new clips go or that originals will be deleted`() {
        val info = uploadPolicyInfo(input(enabled = true, paired = true, verified = true, authPaused = 1, delete = true))
        assertEquals(UploadPolicy.AUTH_PAUSED, info.policy)
        assertTrue(info.detail!!.text.contains("新保存的片段会自动上传到「岗位A」"))
        assertTrue(info.detail.text.contains("上传成功后会删除本机原件"))
        assertTrue(info.detail.warning)
    }

    @Test
    fun `ready policy names the target and reflects wifi and delete settings`() {
        val info = uploadPolicyInfo(input(enabled = true, paired = true, verified = true, waiting = 3, wifi = false, delete = true))
        assertEquals(UploadPolicy.READY, info.policy)
        assertEquals("保存后自动上传到「岗位A」", info.headline.text)
        assertTrue(info.detail!!.text.contains("另有 3 项等待上传"))
        assertTrue(info.detail.text.contains("移动网络下也会上传"))
        assertTrue(info.detail.text.contains("上传成功后会删除本机原件"))
        assertTrue(info.detail.warning)
    }

    @Test
    fun `policy input derives paused and waiting counts from real task rows`() {
        fun task(state: String, hold: String? = null) = UploadTaskEntity(
            clientUploadId = "t-$state-$hold", contentUri = "content://x/$state", fileName = "f", mimeType = "video/mp4",
            sizeBytes = 1, recordedAt = 1, state = state, hold = hold, createdAt = 1, updatedAt = 1,
        )
        val tasks = listOf(
            task(UploadTaskEntity.STATE_AUTH_SUSPECT, UploadTaskEntity.HOLD_AUTH_SUSPECT),
            task(UploadTaskEntity.STATE_QUEUED),
            task(UploadTaskEntity.STATE_DONE),
        )
        val derived = UploadPolicyInput.of(UploadSettings(enabled = true), paired = true, targetVerified = true, targetLabel = null, tasks = tasks)
        assertEquals(1, derived.authPausedCount)
        assertEquals(1, derived.waitingCount)
    }

    // ---- 绑定页说明：区分「这次手选」与「之后的自动上传」
    @Test
    fun `binding note separates the pending manual pick from the future auto policy`() {
        val on = bindingUploadNote(autoUploadOn = true, pendingClip = true, targetLabel = "岗位A")
        assertTrue(on[0].text.contains("仍在等你确认"))
        assertTrue(on[0].text.contains("绑定不会发送它"))
        assertTrue(on[1].warning)
        assertTrue(on[1].text.contains("之后新保存的片段会自动上传"))
        assertTrue(on[1].text.contains("岗位A"))

        val off = bindingUploadNote(autoUploadOn = false, pendingClip = false, targetLabel = null)
        assertEquals(1, off.size)
        assertTrue(off[0].text.contains("自动上传是关闭的"))
    }

    // ---- 片段状态：只认可靠关联
    private fun task(uri: String, state: String, target: UploadTarget = targetA, createdAt: Long = 1) = UploadTaskEntity(
        clientUploadId = "id-$uri-$state-$createdAt", contentUri = uri, fileName = "same-name.mp4", mimeType = "video/mp4",
        sizeBytes = 1234, sha256 = "same-sha", recordedAt = 1_700_000_000_000L, durationMs = 30_000,
        state = state, targetBase = target.base, targetId = target.id, targetLabel = target.label,
        createdAt = createdAt, updatedAt = createdAt,
    )

    @Test
    fun `clip without any task is described as having a local original only`() {
        val s = clipUploadStatus("content://media/1", emptyList())
        assertEquals("本机有原片", s.text)
        assertEquals(ClipStatusTone.LOCAL, s.tone)
        assertFalse(s.hasRecord)
    }

    @Test
    fun `same name size and time with a different uri is not treated as a match`() {
        val other = task("content://media/2", UploadTaskEntity.STATE_DONE)
        val s = clipUploadStatus("content://media/1", listOf(other))
        assertEquals("本机有原片", s.text)
        assertFalse(s.hasRecord)
    }

    @Test
    fun `uploaded to A stays uploaded to A after rebinding to B`() {
        val done = task("content://media/1", UploadTaskEntity.STATE_DONE, targetA)
        val s = clipUploadStatus("content://media/1", listOf(done))
        assertEquals("已上传到「岗位A」", s.text)
        assertEquals(ClipStatusTone.DONE, s.tone)
        assertTrue(s.hasRecord)
    }

    @Test
    fun `pending task state is shown without claiming uploaded`() {
        val queued = clipUploadStatus("content://media/1", listOf(task("content://media/1", UploadTaskEntity.STATE_QUEUED)))
        assertEquals("排队中", queued.text)
        assertEquals(ClipStatusTone.PENDING, queued.tone)

        val paused = clipUploadStatus(
            "content://media/1",
            listOf(task("content://media/1", UploadTaskEntity.STATE_AUTH_SUSPECT).copy(hold = UploadTaskEntity.HOLD_AUTH_SUSPECT)),
        )
        assertEquals("登录失效，已暂停", paused.text)
        assertEquals(ClipStatusTone.PROBLEM, paused.tone)
    }

    @Test
    fun `done plus another pending task lists both facts`() {
        val s = clipUploadStatus(
            "content://media/1",
            listOf(
                task("content://media/1", UploadTaskEntity.STATE_DONE, targetA, createdAt = 1),
                task("content://media/1", UploadTaskEntity.STATE_QUEUED, targetB, createdAt = 2),
            ),
        )
        assertEquals("已上传到「岗位A」；另有 1 项排队中", s.text)
    }

    @Test
    fun `several pending tasks with different waits are enumerated`() {
        val s = clipUploadStatus(
            "content://media/1",
            listOf(
                task("content://media/1", UploadTaskEntity.STATE_QUEUED, targetA, createdAt = 1),
                task("content://media/1", UploadTaskEntity.STATE_FAILED, targetB, createdAt = 2),
            ),
        )
        assertEquals("2 项：排队中、上传失败", s.text)
    }

    // ---- 原件去向
    @Test
    fun `original policy text follows the task decision and the current switch`() {
        val legacy = task("content://media/1", UploadTaskEntity.STATE_QUEUED).copy(deleteOriginalOnSuccess = null)
        val del = task("content://media/1", UploadTaskEntity.STATE_QUEUED).copy(deleteOriginalOnSuccess = true)
        val keep = task("content://media/1", UploadTaskEntity.STATE_QUEUED).copy(deleteOriginalOnSuccess = false)

        assertTrue(taskOriginalLine(legacy, deleteAfterUploadNow = true).text.contains("没有确认过删除"))
        assertTrue(taskOriginalLine(del, deleteAfterUploadNow = true).warning)
        assertTrue(taskOriginalLine(del, deleteAfterUploadNow = true).text.contains("会从本机删除"))
        assertFalse(taskOriginalLine(del, deleteAfterUploadNow = false).warning)
        assertTrue(taskOriginalLine(del, deleteAfterUploadNow = false).text.contains("已被你关闭"))
        assertFalse(taskOriginalLine(keep, deleteAfterUploadNow = true).warning)
    }

    @Test
    fun `confirm card line only promises deletion when the user ticked it`() {
        assertFalse(confirmOriginalLine(deleteChosen = false).warning)
        assertEquals("原件保留在本机", confirmOriginalLine(false).text)
        assertTrue(confirmOriginalLine(deleteChosen = true).warning)
        assertTrue(confirmOriginalLine(true).text.contains("你已确认"))
    }

    @Test
    fun `entity decision rule needs both the task decision and the live switch`() {
        val t = task("content://media/1", UploadTaskEntity.STATE_QUEUED)
        assertFalse(t.copy(deleteOriginalOnSuccess = null).willDeleteOriginal(true))
        assertFalse(t.copy(deleteOriginalOnSuccess = false).willDeleteOriginal(true))
        assertFalse(t.copy(deleteOriginalOnSuccess = true).willDeleteOriginal(false))
        assertTrue(t.copy(deleteOriginalOnSuccess = true).willDeleteOriginal(true))
    }

    // ---- D-120 #6 / D-121 2.2：上传记录 DONE 行的原件状态文案
    // 清理历史用过去时；当前是否仍可用只按实查结果，已确认删除才显示「原件：已删除」
    @Test
    fun `done original line distinguishes deleted kept failed and unconfirmed`() {
        assertEquals("原件：已删除", doneOriginalLine(UploadTaskEntity.ORIGINAL_CLEANUP_DELETED, null).text)
        assertFalse(doneOriginalLine(UploadTaskEntity.ORIGINAL_CLEANUP_DELETED, null).warning)
        assertEquals("原件删除失败", doneOriginalLine(UploadTaskEntity.ORIGINAL_CLEANUP_FAILED, null).text)
        assertTrue(doneOriginalLine(UploadTaskEntity.ORIGINAL_CLEANUP_FAILED, null).warning)
        assertEquals("无法确认原件", doneOriginalLine(UploadTaskEntity.ORIGINAL_CLEANUP_UNKNOWN, null).text)
        assertTrue(doneOriginalLine(UploadTaskEntity.ORIGINAL_CLEANUP_UNKNOWN, null).warning)

        // 历史/未落结果的行：按实查结果；查询失败如实显示无法确认
        assertEquals("原件：正在核对本机文件…", doneOriginalLine(null, null).text)
        assertEquals("原件：在本机", doneOriginalLine(null, OriginalPresence.PRESENT).text)
        assertEquals("原件：已删除", doneOriginalLine(null, OriginalPresence.ABSENT).text)
        assertEquals("无法确认原件", doneOriginalLine(null, OriginalPresence.UNKNOWN).text)
        assertTrue(doneOriginalLine(null, OriginalPresence.UNKNOWN).warning)
    }

    @Test
    fun `kept cleanup history is past tense and current presence is verified separately`() {
        // 清理时的历史决定用过去时，不直接断言现在仍在
        assertEquals("原件：上传后已保留；正在核对本机文件…", doneOriginalLine(UploadTaskEntity.ORIGINAL_CLEANUP_KEPT, null).text)
        // 当前仍可读才显示在本机
        assertEquals("原件：在本机（上传后已保留）", doneOriginalLine(UploadTaskEntity.ORIGINAL_CLEANUP_KEPT, OriginalPresence.PRESENT).text)
        assertFalse(doneOriginalLine(UploadTaskEntity.ORIGINAL_CLEANUP_KEPT, OriginalPresence.PRESENT).warning)
        // 实查确认已不在本机才显示已删除
        assertEquals("原件：已删除（上传后已保留）", doneOriginalLine(UploadTaskEntity.ORIGINAL_CLEANUP_KEPT, OriginalPresence.ABSENT).text)
        assertFalse(doneOriginalLine(UploadTaskEntity.ORIGINAL_CLEANUP_KEPT, OriginalPresence.ABSENT).warning)
        // 无法确认时不写已删除
        val unknown = doneOriginalLine(UploadTaskEntity.ORIGINAL_CLEANUP_KEPT, OriginalPresence.UNKNOWN)
        assertEquals("无法确认原件（上传后已保留）", unknown.text)
        assertTrue(unknown.warning)
        assertFalse(unknown.text.contains("已删除"))
    }

    @Test
    fun `current presence is rechecked for done rows without a confirmed deletion`() {
        // 未落清理结果的历史行与 KEPT 行都必须实查当前文件；已确认删除的行无需再查
        assertTrue(shouldCheckOriginalPresence(UploadTaskEntity.STATE_DONE, null))
        assertTrue(shouldCheckOriginalPresence(UploadTaskEntity.STATE_DONE, UploadTaskEntity.ORIGINAL_CLEANUP_KEPT))
        assertFalse(shouldCheckOriginalPresence(UploadTaskEntity.STATE_DONE, UploadTaskEntity.ORIGINAL_CLEANUP_DELETED))
        assertFalse(shouldCheckOriginalPresence(UploadTaskEntity.STATE_DONE, UploadTaskEntity.ORIGINAL_CLEANUP_FAILED))
        assertFalse(shouldCheckOriginalPresence(UploadTaskEntity.STATE_DONE, UploadTaskEntity.ORIGINAL_CLEANUP_UNKNOWN))
        assertFalse(shouldCheckOriginalPresence(UploadTaskEntity.STATE_QUEUED, null))
        assertFalse(shouldCheckOriginalPresence(UploadTaskEntity.STATE_UPLOADING, UploadTaskEntity.ORIGINAL_CLEANUP_KEPT))
    }

    @Test
    fun `raw state text covers every persisted state`() {
        listOf(
            UploadTaskEntity.STATE_QUEUED, UploadTaskEntity.STATE_UPLOADING, UploadTaskEntity.STATE_RETRY_WAIT,
            UploadTaskEntity.STATE_AUTH_SUSPECT, UploadTaskEntity.STATE_UNRESOLVED, UploadTaskEntity.STATE_DONE,
            UploadTaskEntity.STATE_FAILED,
        ).forEach { assertNotNull(rawStateText(it)) }
    }
}

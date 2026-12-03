package com.highlightrecorder.upload

import com.highlightrecorder.upload.db.UploadTaskEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PATCH-APK-03 纯 JVM 验收：目标身份不可变快照与守卫判定。
 *
 * 覆盖（对应 GPT #7137537526 的矩阵）：
 *  同 URI 异目标 → 阻断；同目标新 token（换 deviceId）→ 放行；
 *  不同 base → 阻断；legacy null 任务 → 阻断；DEBUG 静态令牌仅未配对时旁路；
 *  任务快照持久化字段映射（savedTarget）。
 * 「零 HTTP」由处理决定为 Block 保证；弱确认同样复用同一 binding（见 Worker）。
 */
class UploadTargetTest {

    private fun target(
        base: String = "https://drive.example.com",
        id: String = TARGET_A,
        label: String? = "玩家协管空间 · oa-607",
    ) = UploadTarget(base, id, label)

    private fun binding(
        target: UploadTarget = target(),
        token: String = "sdkt_token_a",
        uri: String = "cloudreve://evidence/mobile",
        deviceId: Long = 7L,
    ) = PairedUploadSnapshot(target, uri, token, deviceId)

    private fun task(saved: UploadTarget?) = UploadTaskEntity(
        clientUploadId = "id-1",
        contentUri = "content://clip/1",
        fileName = "replay-1.mp4",
        mimeType = "video/mp4",
        sizeBytes = 1024,
        sha256 = null,
        recordedAt = 0L,
        createdAt = 0L,
        updatedAt = 0L,
        targetBase = saved?.base,
        targetId = saved?.id,
        targetLabel = saved?.label,
    )

    @Test
    fun targetValidityAndMatching() {
        assertTrue(target().valid())
        assertFalse(UploadTarget("", TARGET_A).valid())
        assertFalse(UploadTarget("https://x", "v2:abc").valid())
        assertFalse(UploadTarget("https://x", "v1:xyz").valid())

        // 末尾斜杠归一；不同 base / 不同 id 一律不匹配
        assertTrue(target().matches(target(base = "https://drive.example.com/")))
        assertFalse(target().matches(target(base = "https://other.example.com")))
        assertFalse(target().matches(target(id = TARGET_B)))
        assertFalse(target().matches(null))
        assertFalse(UploadTarget("", TARGET_A).matches(target()))
    }

    @Test
    fun snapshotUsableRequiresAllParts() {
        assertTrue(binding().usable())
        assertFalse(binding(token = "").usable())
        assertFalse(binding(uri = "").usable())
        assertFalse(binding(target = UploadTarget("https://x", "bad")).usable())
        // credentials 只用快照内 token（注入的固定 provider）
        assertTrue(binding().credentials().isConfigured())
    }

    // 同通用 URI、不同目标（另一岗位/另一人）→ 阻断
    @Test
    fun sameUriDifferentTargetBlocks() {
        val decision = decideUploadTarget(
            binding = binding(),
            configuredBase = "https://drive.example.com",
            saved = target(id = TARGET_B),
            staticFallbackAllowed = false,
        )
        assertTrue(decision is TargetGuardDecision.Block)
        assertTrue((decision as TargetGuardDecision.Block).reason.contains("目标已变化"))
    }

    // 同一人同岗换新 token/device（目标相同）→ 放行
    @Test
    fun sameTargetNewTokenAllowed() {
        val decision = decideUploadTarget(
            binding = binding(token = "sdkt_new", deviceId = 999L),
            configuredBase = "https://drive.example.com",
            saved = target(),
            staticFallbackAllowed = false,
        )
        assertTrue(decision is TargetGuardDecision.AllowBinding)
    }

    // 不同 base（即使 target id 相同）→ 阻断
    @Test
    fun differentBaseBlocks() {
        val decision = decideUploadTarget(
            binding = binding(),
            configuredBase = "https://evil.example.com",
            saved = target(base = "https://evil.example.com"),
            staticFallbackAllowed = false,
        )
        assertTrue(decision is TargetGuardDecision.Block)
        assertTrue((decision as TargetGuardDecision.Block).reason.contains("服务器地址"))
    }

    // legacy 任务（无快照）→ 阻断；不得用当前设置补成可信
    @Test
    fun legacyTaskWithoutTargetBlocks() {
        val decision = decideUploadTarget(
            binding = binding(),
            configuredBase = "https://drive.example.com",
            saved = null,
            staticFallbackAllowed = false,
        )
        assertTrue(decision is TargetGuardDecision.Block)
        assertTrue((decision as TargetGuardDecision.Block).reason.contains("旧数据"))
        assertNull(task(null).savedTarget())
    }

    // 未配对：仅 DEBUG 静态令牌旁路；否则阻断
    @Test
    fun unpairedStaticFallbackOnlyWhenAllowed() {
        val allowed = decideUploadTarget(
            binding = null,
            configuredBase = "https://drive.example.com",
            saved = null,
            staticFallbackAllowed = true,
        )
        assertEquals(TargetGuardDecision.AllowStaticDebug, allowed)

        val blocked = decideUploadTarget(
            binding = null,
            configuredBase = "https://drive.example.com",
            saved = null,
            staticFallbackAllowed = false,
        )
        assertTrue(blocked is TargetGuardDecision.Block)
        assertTrue((blocked as TargetGuardDecision.Block).reason.contains("未验证"))
    }

    // 旧配对缺 base/target（binding 不可用）→ 按未验证处理
    @Test
    fun unusableBindingBlocksEvenWithSavedTarget() {
        val decision = decideUploadTarget(
            binding = binding(token = ""),
            configuredBase = "https://drive.example.com",
            saved = target(),
            staticFallbackAllowed = false,
        )
        assertTrue(decision is TargetGuardDecision.Block)
    }

    // 任务快照映射：合法→目标；残缺→null
    @Test
    fun taskSavedTargetMapping() {
        val ok = task(target())
        assertNotNull(ok.savedTarget())
        assertTrue(ok.savedTarget()!!.matches(target()))

        assertNull(task(null).savedTarget())
        assertNull(task(UploadTarget("https://x", "bad")).savedTarget())
        assertNull(
            UploadTaskEntity(
                clientUploadId = "id-2", contentUri = "u", fileName = "f", mimeType = "video/mp4",
                sizeBytes = 1, recordedAt = 0, createdAt = 0, updatedAt = 0,
                targetBase = "https://drive.example.com", targetId = null,
            ).savedTarget(),
        )
    }

    // Room 迁移入口存在且为 v1→v2（@Database 注解为 BINARY retention，
    // 版本号以迁移对象的 start/end 为准；DDL 执行需 instrumentation，见报告）
    @Test
    fun migrationOneToTwoDeclared() {
        val m = com.highlightrecorder.upload.db.UploadDatabase.MIGRATION_1_2
        assertNotNull(m)
        assertEquals(1, m.startVersion)
        assertEquals(2, m.endVersion)
    }

    companion object {
        private const val TARGET_A = "v1:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        private const val TARGET_B = "v1:fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"
    }

    // PATCH-APK-03b：曾配对（凭据记录存在）不得走静态令牌；已有快照任务也不得
    @Test
    fun staticFallbackNeverForCredentialedOrSnapshottedTasks() {
        val withRecord = decideUploadTarget(
            binding = null,
            configuredBase = "https://drive.example.com",
            saved = null,
            staticFallbackAllowed = true,
            credentialRecordPresent = true,
        )
        assertTrue(withRecord is TargetGuardDecision.Block)
        assertTrue((withRecord as TargetGuardDecision.Block).reason.contains("配对凭据存在"))

        val withSnapshot = decideUploadTarget(
            binding = null,
            configuredBase = "https://drive.example.com",
            saved = target(),
            staticFallbackAllowed = true,
            credentialRecordPresent = false,
        )
        assertTrue(withSnapshot is TargetGuardDecision.Block)
        assertTrue((withSnapshot as TargetGuardDecision.Block).reason.contains("静态令牌"))

        // 真正未配对且无快照 → 才允许 DEBUG 静态路径
        assertEquals(
            TargetGuardDecision.AllowStaticDebug,
            decideUploadTarget(null, "https://drive.example.com", null, true, false),
        )
    }

    // 改投校验：弹窗显示 B、确认时绑定已变 C → 拒绝（不得提交 C）
    @Test
    fun retargetRejectsWhenBindingChangedAfterDialog() {
        val shownB = target(base = "https://b.example.com")
        val nowC = target(base = "https://c.example.com")
        assertFalse(
            canRetarget(
                taskState = UploadTaskEntity.STATE_UNRESOLVED,
                expectedOld = null,
                actualOld = null,
                confirmedNew = shownB,
                currentTarget = nowC,
            ),
        )
        // 绑定未变 → 允许
        assertTrue(
            canRetarget(UploadTaskEntity.STATE_UNRESOLVED, null, null, shownB, shownB),
        )
    }

    // 改投校验：旧目标不一致 / 上传中 / 已完成 一律拒绝
    @Test
    fun retargetRejectsStaleOrBusyTasks() {
        val old = target(id = TARGET_B)
        assertFalse(canRetarget(UploadTaskEntity.STATE_UNRESOLVED, old, target(), target(), target()))
        assertFalse(canRetarget(UploadTaskEntity.STATE_UPLOADING, null, null, target(), target()))
        assertFalse(canRetarget(UploadTaskEntity.STATE_DONE, null, null, target(), target()))
        // legacy 任务（expectedOld=null, actualOld!=null）也不匹配
        assertFalse(canRetarget(UploadTaskEntity.STATE_UNRESOLVED, null, target(), target(), target()))
        // 已匹配任务：expectedOld 必须等价于 actualOld
        assertTrue(canRetarget(UploadTaskEntity.STATE_RETRY_WAIT, target(), target(), target(), target()))
    }

    // 旧 WorkRequest 只能驱动 QUEUED/RETRY_WAIT
    @Test
    fun runnableStateGating() {
        assertTrue(isUploadRunnableState(UploadTaskEntity.STATE_QUEUED))
        assertTrue(isUploadRunnableState(UploadTaskEntity.STATE_RETRY_WAIT))
        for (s in listOf(
            UploadTaskEntity.STATE_UPLOADING, UploadTaskEntity.STATE_DONE,
            UploadTaskEntity.STATE_UNRESOLVED, UploadTaskEntity.STATE_FAILED,
        )) {
            assertFalse(s, isUploadRunnableState(s))
        }
    }
}

package com.highlightrecorder.upload

import com.highlightrecorder.upload.db.UploadTaskEntity

/**
 * PATCH-APK-03：上传目标的不可变身份（服务端签发的 ingest_target_id + 配对时
 * 已验证的 base）。通用 ingest_uri（cloudreve://evidence/mobile）两岗/两人完全
 * 相同，不能当身份；DeviceID 也不稳定（正常重配对会变）。
 *
 * 该标识只用于队列防误投：上传仍走服务端 ACL，客户端不能用它指定任意目标。
 */
data class UploadTarget(
    val base: String,
    val id: String,
    val label: String? = null,
) {
    fun valid(): Boolean = base.isNotBlank() && ID_PATTERN.matches(id)

    fun matches(other: UploadTarget?): Boolean =
        other != null && valid() && other.valid() &&
            base.trimEnd('/') == other.base.trimEnd('/') && id == other.id

    companion object {
        private val ID_PATTERN = Regex("v1:[0-9a-f]{64}")
    }
}

/**
 * 配对快照：一个 WorkManager 执行期内不可变的 base + target + token + uri。
 * 刻意不是 data class —— 默认 toString 绝不暴露 token。
 */
class PairedUploadSnapshot(
    val target: UploadTarget,
    val ingestUri: String,
    private val token: String,
    val deviceId: Long,
) {
    fun usable(): Boolean = target.valid() && ingestUri.isNotBlank() && token.isNotBlank()

    fun credentials(): CredentialProvider = StaticTokenCredentialProvider(token)
}

/** 任务持久化的目标快照（Room 1→2 迁移新增列；legacy 任务为 null）。 */
fun UploadTaskEntity.savedTarget(): UploadTarget? {
    val base = targetBase ?: return null
    val id = targetId ?: return null
    return UploadTarget(base, id, targetLabel).takeIf { it.valid() }
}

/** 目标守卫判定（纯函数，便于 JVM 单测；Worker 与 UI 共用同一语义）。 */
sealed interface TargetGuardDecision {
    /** 已配对且任务目标 == 当前绑定 → 用 binding 上传 */
    data class AllowBinding(val binding: PairedUploadSnapshot) : TargetGuardDecision

    /** 未配对但 DEBUG 静态令牌路径（显式隔离，release 不放行） */
    object AllowStaticDebug : TargetGuardDecision

    /** 阻断：任务保持 UNRESOLVED、原件保留、零 HTTP */
    data class Block(val reason: String) : TargetGuardDecision
}

/**
 * @param binding 当前配对快照（未配对/旧数据缺 base 或 target id = null）
 * @param configuredBase 设置页当前服务器地址（原始串）
 * @param saved 任务入队时保存的目标快照（legacy = null）
 * @param staticFallbackAllowed 仅 DEBUG 且未配对且静态令牌非空时为 true
 */
fun decideUploadTarget(
    binding: PairedUploadSnapshot?,
    configuredBase: String,
    saved: UploadTarget?,
    staticFallbackAllowed: Boolean,
): TargetGuardDecision {
    if (binding == null || !binding.usable()) {
        return if (staticFallbackAllowed) {
            TargetGuardDecision.AllowStaticDebug
        } else {
            TargetGuardDecision.Block("上传目标未验证（未配对或旧配对缺少服务端目标身份）；原件保留，请重新配对后逐项处理")
        }
    }
    val target = binding.target
    if (configuredBase.trim().trimEnd('/') != target.base.trimEnd('/')) {
        return TargetGuardDecision.Block("服务器地址与配对绑定不一致；未发送任何文件或令牌，请在目标站点重新配对")
    }
    if (saved == null) {
        return TargetGuardDecision.Block("任务为旧数据（无目标快照）；为避免误投未自动上传，请在队列逐项确认后重试")
    }
    if (!saved.matches(target)) {
        return TargetGuardDecision.Block("上传目标已变化（重新配对改变了落点身份）；原件保留，请核对后逐项确认")
    }
    return TargetGuardDecision.AllowBinding(binding)
}

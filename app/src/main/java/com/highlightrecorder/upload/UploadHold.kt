package com.highlightrecorder.upload

import com.highlightrecorder.upload.db.UploadTaskEntity

/**
 * 任务「现在为什么没有在上传」的唯一分类口径。队列页、协调器与测试都用它,
 * 不再由 UI 按状态名和 nextRetryAt 猜。五种等待原因彼此独立:
 *
 * - [NETWORK_BACKOFF] 网络错误/5xx/会话重建:RETRY_WAIT 且有下一次重试时刻,
 *   由 WorkManager 退避重试;重启、换网后照常续传;
 * - [AUTH_SUSPECT] 认证拒绝(401/40020:撤销/冻结/权限回收,服务端不区分):
 *   独立状态,凭据与原件保留,重启与换网都不会重新上传,只走受限鉴权探测、
 *   重新配对或用户逐项操作;
 * - [AUTO_UPLOAD_OFF] 「保存后自动上传」关闭,自动任务原样留在队列;
 * - [TARGET_UNCLEAR] 未配对、目标已变化、站点不一致、旧数据缺目标:零 HTTP;
 * - [RESULT_UNKNOWN] 同名冲突/会话失效后无法确认是否已落件:不自动重传。
 */
enum class UploadWaitKind {
    RUNNABLE,
    NETWORK_BACKOFF,
    AUTH_SUSPECT,
    AUTO_UPLOAD_OFF,
    TARGET_UNCLEAR,
    RESULT_UNKNOWN,
    FAILED,
    DONE,
}

/**
 * D-122：旧版本遗留的「孤儿暂停行」——RETRY_WAIT 且既无下一次重试时刻也无 hold
 * (D-89 之前的认证暂停与「上传未启用」都写成这样，无法区分)。
 * 只有这种行需要归一化为显式认证暂停；正常定时重试(nextRetryAt!=null)与已有 hold
 * 的行不属于旧行特征，保持原契约处理。
 */
internal fun isLegacyPausedRow(task: UploadTaskEntity): Boolean =
    task.state == UploadTaskEntity.STATE_RETRY_WAIT &&
        task.nextRetryAt == null &&
        task.hold == null

fun waitKindOf(task: UploadTaskEntity): UploadWaitKind = when (task.state) {
    UploadTaskEntity.STATE_DONE -> UploadWaitKind.DONE
    UploadTaskEntity.STATE_FAILED -> UploadWaitKind.FAILED
    UploadTaskEntity.STATE_AUTH_SUSPECT -> UploadWaitKind.AUTH_SUSPECT
    UploadTaskEntity.STATE_UNRESOLVED -> when (task.hold) {
        UploadTaskEntity.HOLD_TARGET_UNCLEAR -> UploadWaitKind.TARGET_UNCLEAR
        UploadTaskEntity.HOLD_RESULT_UNKNOWN -> UploadWaitKind.RESULT_UNKNOWN
        // 历史数据没有 hold:旧代码只在「确认不充分」时写 UNRESOLVED,其余进不了该状态
        else -> if (task.lastError?.contains("确认不充分") == true) {
            UploadWaitKind.RESULT_UNKNOWN
        } else {
            UploadWaitKind.TARGET_UNCLEAR
        }
    }
    UploadTaskEntity.STATE_QUEUED, UploadTaskEntity.STATE_UPLOADING ->
        if (task.hold == UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF) UploadWaitKind.AUTO_UPLOAD_OFF else UploadWaitKind.RUNNABLE
    UploadTaskEntity.STATE_RETRY_WAIT -> when {
        task.hold == UploadTaskEntity.HOLD_AUTO_UPLOAD_OFF -> UploadWaitKind.AUTO_UPLOAD_OFF
        task.nextRetryAt != null -> UploadWaitKind.NETWORK_BACKOFF
        // 历史数据(D-89 之前):认证暂停与「上传未启用」都写成 RETRY_WAIT 且无重试时刻,
        // 无法区分——按更需要人工的认证暂停处理,只能经受限鉴权探测或用户操作恢复
        else -> UploadWaitKind.AUTH_SUSPECT
    }
    else -> UploadWaitKind.FAILED
}

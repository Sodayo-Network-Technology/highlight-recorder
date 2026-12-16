package com.highlightrecorder.ui

import androidx.annotation.StringRes
import com.highlightrecorder.R
import com.highlightrecorder.upload.UploadWaitKind
import com.highlightrecorder.upload.db.UploadTaskEntity
import com.highlightrecorder.upload.waitKindOf

/**
 * D-105：上传记录显示层的纯逻辑（不依赖 Compose/Android，JVM 可测）。
 * 状态归类复用 [waitKindOf]（持久化 state + hold），不按 nextRetryAt 或文件名猜。
 */

/** 系统剪贴板的小接口；测试注入替身，断言用户点击时只写入一次。 */
fun interface TextClipboard {
    /** 只在用户主动点击时调用；实现负责写入系统剪贴板。 */
    fun copyText(label: String, text: String)
}

/**
 * 用户主动点击「复制文件名」时才调用；只写一个名称（任务实际送出的 fileName）。
 * 空名称不写、不造名称。返回是否写入。
 */
fun copyFileName(clipboard: TextClipboard, fileName: String): Boolean {
    if (fileName.isBlank()) return false
    clipboard.copyText("fileName", fileName)
    return true
}

/**
 * 任务状态对应的状态文案资源（逐字简体）。
 * 待传、重试、暂停、目标未确认、自动上传关闭等一律不得映射到成功文案。
 */
@StringRes
fun uploadStatusTextRes(task: UploadTaskEntity): Int = when (waitKindOf(task)) {
    UploadWaitKind.DONE -> R.string.upload_status_done
    UploadWaitKind.FAILED -> R.string.upload_status_failed
    UploadWaitKind.AUTH_SUSPECT -> R.string.upload_status_auth_suspect
    UploadWaitKind.AUTO_UPLOAD_OFF -> R.string.upload_status_auto_upload_off
    UploadWaitKind.TARGET_UNCLEAR -> R.string.upload_status_target_unclear
    UploadWaitKind.RESULT_UNKNOWN -> R.string.upload_status_unresolved
    UploadWaitKind.NETWORK_BACKOFF -> R.string.upload_status_retry_wait
    UploadWaitKind.RUNNABLE ->
        if (task.state == UploadTaskEntity.STATE_UPLOADING) {
            R.string.upload_status_uploading
        } else {
            R.string.upload_status_queued
        }
}

/** DONE 才用「上传时文件名」（就是实际送给 Drive 的名字）；其它状态用「待上传文件名」。 */
@StringRes
fun uploadFileNameLabelRes(task: UploadTaskEntity): Int =
    if (task.state == UploadTaskEntity.STATE_DONE) {
        R.string.upload_file_uploaded_label
    } else {
        R.string.upload_file_pending_label
    }

/** 显示用文件名；空名不造名称（由 UI 显示「文件名未记录」）。 */
fun displayFileName(task: UploadTaskEntity): String? =
    task.fileName.takeIf { it.isNotBlank() }

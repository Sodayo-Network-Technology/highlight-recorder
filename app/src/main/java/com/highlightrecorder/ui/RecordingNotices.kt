package com.highlightrecorder.ui

import com.highlightrecorder.data.AudioSource
import com.highlightrecorder.data.needsMic
import com.highlightrecorder.upload.UploadSettings
import com.highlightrecorder.upload.UploadTarget
import com.highlightrecorder.upload.UploadWaitKind
import com.highlightrecorder.upload.db.UploadTaskEntity
import com.highlightrecorder.upload.savedTarget
import com.highlightrecorder.upload.waitKindOf

/**
 * D-96：首页/知情页/绑定页用来「如实说明当前状态」的纯逻辑。
 * 不依赖 Android/Compose，JVM 可测。所有文案来自真实设置或服务反馈，
 * 不写死「仅设备声音」「自动上传关闭」「仅存本机」这类默认值。
 */

/**
 * 本次采集的音频实况（由 RecordingService 按管线真实结果发布；未录制为 null）。
 * @param settingAtStart 开始时用户在设置里选的音源
 * @param requested 开始时实际请求的音源（麦克风缺权限时服务已降级）
 * @param effective 正在采集的音源；null=没有在采集音频（无声）
 * @param unavailableReason 无声的原因
 * @param packetsEmitted 已编码的音频包数量；为 0 时不代表已录到声音
 */
data class CaptureAudioState(
    val settingAtStart: AudioSource,
    val requested: AudioSource,
    val effective: AudioSource?,
    val unavailableReason: String? = null,
    val packetsEmitted: Long = 0L,
)

fun audioSourceName(source: AudioSource): String = when (source) {
    AudioSource.INTERNAL -> "设备声音"
    AudioSource.MIC -> "麦克风"
    AudioSource.INTERNAL_AND_MIC -> "设备声音+麦克风"
    AudioSource.MUTE -> "静音"
}

/** 一条带强调级别的说明：warning 非空表示需要用户注意（权限缺失、无声、不会上传等）。 */
data class NoticeLine(val text: String, val warning: Boolean = false)

/** 开始回录前：按设置说明「将录到什么声音」。 */
fun plannedAudioLine(selected: AudioSource, micGranted: Boolean): List<NoticeLine> {
    val head = NoticeLine("整个屏幕 · 声音：${audioSourceName(selected)}")
    return if (selected.needsMic() && !micGranted) {
        listOf(
            head,
            NoticeLine("麦克风权限未授予：开始后本次改为只录设备声音。想录麦克风，请先在设置里授权。", warning = true),
        )
    } else {
        listOf(head)
    }
}

/**
 * 录制中：按服务实际结果说明声音。没有服务反馈（[capture] 为 null）时不断言已录到声音。
 * 返回的最后一行可能是「设置已改、下次生效」的说明。
 */
fun captureAudioLines(selected: AudioSource, capture: CaptureAudioState?): List<NoticeLine> {
    if (capture == null) {
        return listOf(NoticeLine("声音：暂未取得本次采集的音频状态", warning = true))
    }
    val out = ArrayList<NoticeLine>()
    val effective = capture.effective
    when {
        capture.requested == AudioSource.MUTE ->
            out += NoticeLine("本次声音：静音（按开始时的设置不录声音）")
        effective == null -> out += NoticeLine(
            "本次无声：${capture.unavailableReason ?: "音频不可用"}",
            warning = true,
        )
        capture.packetsEmitted <= 0L -> out += NoticeLine(
            "本次声音：${audioSourceName(effective)}（暂未收到音频数据）",
            warning = true,
        )
        else -> out += NoticeLine("本次声音：${audioSourceName(effective)}")
    }
    // 实际在录的与开始时选的不同：说明原因
    if (effective != null && effective != capture.settingAtStart) {
        val why = when {
            capture.settingAtStart.needsMic() && !effective.needsMic() -> "麦克风不可用，本次已改为只录设备声音"
            capture.settingAtStart == AudioSource.INTERNAL_AND_MIC && effective == AudioSource.MIC -> "设备声音不可用，本次只录麦克风"
            capture.settingAtStart == AudioSource.INTERNAL_AND_MIC && effective == AudioSource.INTERNAL -> "麦克风不可用，本次只录设备声音"
            else -> null
        }
        why?.let { out += NoticeLine(it, warning = true) }
    }
    // 录制期间改了设置：本次不变，下次生效
    if (selected != capture.settingAtStart) {
        out += NoticeLine("设置已改为「${audioSourceName(selected)}」，下次开始回录时生效")
    }
    return out
}

/**
 * 悬浮球横幅。
 *
 * 系统只在本次投屏会话期间才允许本应用画悬浮窗，设置页里的悬浮窗权限并不会因此永久开启。
 * 所以录制中必须用服务的实际判定（[usable]），未录制时用权限状态；同一个缓存值不能两头用。
 * 返回 null 表示不需要横幅。
 */
fun overlayBannerLine(recording: Boolean, usable: Boolean, hidden: Boolean): String? = when {
    usable -> null
    recording && hidden -> "悬浮球已在设置里隐藏：本次录制请用本页按钮保存和停止。"
    recording -> "本次录制悬浮球不可用：请用本页按钮保存和停止。开启悬浮窗权限后，游戏中也会显示悬浮球。"
    hidden -> null
    else -> "未开启悬浮窗：录制时用本页按钮保存和停止；开启后游戏中也会显示悬浮球。"
}

/** 录制中按钮下方的悬浮球说明；未录制时为 null。 */
fun overlayHintLine(recording: Boolean, usable: Boolean, hidden: Boolean): String? = when {
    !recording -> null
    usable -> "游戏中：单击悬浮球保存，长按停止。本页按钮同样可用。"
    hidden -> "悬浮球已隐藏：请用本页按钮保存和停止。"
    else -> "本次录制悬浮球不可用：请用本页按钮保存和停止。"
}

/** 当前上传策略的分类。 */
enum class UploadPolicy { OFF, ADDRESS_INVALID, NOT_PAIRED, TARGET_UNVERIFIED, AUTH_PAUSED, READY }

data class UploadPolicyInput(
    val enabled: Boolean,
    val serverUrlValid: Boolean,
    val paired: Boolean,
    val targetVerified: Boolean,
    val targetLabel: String?,
    val authPausedCount: Int = 0,
    val waitingCount: Int = 0,
    /** 需要人工处理：目标待确认 / 上传失败。这些任务不会自己发出去。 */
    val attentionCount: Int = 0,
    val wifiOnly: Boolean = true,
    val deleteAfterUpload: Boolean = false,
) {
    companion object {
        fun of(
            settings: UploadSettings,
            paired: Boolean,
            targetVerified: Boolean,
            targetLabel: String?,
            tasks: List<UploadTaskEntity> = emptyList(),
        ) = UploadPolicyInput(
            enabled = settings.enabled,
            serverUrlValid = settings.serverUrlValid,
            paired = paired,
            targetVerified = targetVerified,
            targetLabel = targetLabel,
            authPausedCount = tasks.count { waitKindOf(it) == UploadWaitKind.AUTH_SUSPECT },
            waitingCount = tasks.count {
                it.state == UploadTaskEntity.STATE_QUEUED || it.state == UploadTaskEntity.STATE_UPLOADING ||
                    it.state == UploadTaskEntity.STATE_RETRY_WAIT
            },
            attentionCount = tasks.count {
                it.state == UploadTaskEntity.STATE_UNRESOLVED || it.state == UploadTaskEntity.STATE_FAILED
            },
            wifiOnly = settings.wifiOnly,
            deleteAfterUpload = settings.deleteAfterUpload,
        )
    }
}

data class UploadPolicyInfo(
    val policy: UploadPolicy,
    /** 一句话说明「保存后会不会自动上传」。 */
    val headline: NoticeLine,
    /** 补充说明（可能为空）。 */
    val detail: NoticeLine?,
    /** 已确认但还没完成的上传（可能为空）：排队、暂停或需人工处理的任务数。 */
    val unfinished: NoticeLine? = null,
)

/** 已确认但未完成的任务：等待 / 登录失效暂停 / 需处理；没有则返回 null。 */
private fun unfinishedLine(input: UploadPolicyInput, head: String): NoticeLine? {
    val total = input.waitingCount + input.authPausedCount + input.attentionCount
    if (total <= 0) return null
    val parts = ArrayList<String>()
    if (input.waitingCount > 0) parts += "等待发送 ${input.waitingCount}"
    if (input.authPausedCount > 0) parts += "登录失效暂停 ${input.authPausedCount}"
    if (input.attentionCount > 0) parts += "需处理 ${input.attentionCount}"
    return NoticeLine(
        "$head $total 项未完成（${parts.joinToString("、")}），请到上传记录查看。",
        warning = input.authPausedCount > 0 || input.attentionCount > 0,
    )
}

/**
 * 保存后的上传策略：与 QueueCoordinator / UploadTaskRunner 的真实判定保持一致
 * （enabled && 地址有效 && 已配对或静态令牌；目标可信才排队；认证暂停如实说明）。
 */
fun uploadPolicyInfo(input: UploadPolicyInput): UploadPolicyInfo = when {
    !input.enabled -> UploadPolicyInfo(
        UploadPolicy.OFF,
        NoticeLine("自动上传关闭：保存的片段只留在本机"),
        NoticeLine("需要时在片库手动选择上传，逐段确认接收位置。"),
        unfinishedLine(input, "上传记录里有"),
    )
    !input.serverUrlValid -> UploadPolicyInfo(
        UploadPolicy.ADDRESS_INVALID,
        NoticeLine("自动上传已开启，但云盘地址无效：保存的片段不会上传", warning = true),
        NoticeLine("请到「设备绑定」核对云盘地址。"),
        unfinishedLine(input, "地址修好前不会发送的"),
    )
    !input.paired -> UploadPolicyInfo(
        UploadPolicy.NOT_PAIRED,
        NoticeLine("自动上传已开启，但还没绑定设备：保存的片段只留在本机", warning = true),
        NoticeLine("绑定后，之后新保存的片段会自动上传；本机已有的片段不会自动上传。"),
        unfinishedLine(input, "未绑定期间不会发送的"),
    )
    !input.targetVerified -> UploadPolicyInfo(
        UploadPolicy.TARGET_UNVERIFIED,
        NoticeLine("自动上传已开启，但接收位置未验证：保存的片段不会上传", warning = true),
        NoticeLine("请重新绑定或联系管理员核对岗位。"),
        unfinishedLine(input, "接收位置核对前不会发送的"),
    )
    input.authPausedCount > 0 -> {
        // 暂停只影响旧任务：新保存片段的去向（含删除原件）仍要说清，不能被暂停提示盖住
        val where = input.targetLabel?.takeIf { it.isNotBlank() } ?: "已绑定的接收位置"
        UploadPolicyInfo(
            UploadPolicy.AUTH_PAUSED,
            NoticeLine("自动上传开启；有 ${input.authPausedCount} 项因登录失效暂停", warning = true),
            NoticeLine(
                buildString {
                    append("重新绑定同一账号和岗位后，暂停的片段会继续上传。")
                    append("新保存的片段会自动上传到「$where」。")
                    append(if (input.wifiOnly) "仅 Wi-Fi 上传。" else "移动网络下也会上传。")
                    if (input.deleteAfterUpload) append("上传成功后会删除本机原件。")
                },
                warning = input.deleteAfterUpload,
            ),
            unfinishedLine(input, "合计"),
        )
    }
    else -> {
        val where = input.targetLabel?.takeIf { it.isNotBlank() } ?: "已绑定的接收位置"
        UploadPolicyInfo(
            UploadPolicy.READY,
            NoticeLine("保存后自动上传到「$where」"),
            buildString {
                if (input.waitingCount > 0) append("另有 ${input.waitingCount} 项等待上传。")
                append(if (input.wifiOnly) "仅 Wi-Fi 上传。" else "移动网络下也会上传。")
                if (input.deleteAfterUpload) append("上传成功后会删除本机原件。")
            }.takeIf { it.isNotEmpty() }?.let { NoticeLine(it, warning = input.deleteAfterUpload) },
            if (input.attentionCount > 0) {
                NoticeLine("另有 ${input.attentionCount} 项需要处理（上传失败或接收位置待确认），不会自动发送。", warning = true)
            } else {
                null
            },
        )
    }
}

/** 绑定页用：说明「这次手选」与「后续自动上传」两件事。 */
fun bindingUploadNote(autoUploadOn: Boolean, pendingClip: Boolean, targetLabel: String?): List<NoticeLine> {
    val out = ArrayList<NoticeLine>()
    if (pendingClip) {
        out += NoticeLine("你刚才选的片段仍在等你确认：绑定不会发送它。")
    }
    if (autoUploadOn) {
        out += NoticeLine(
            "自动上传已开启：绑定后，之后新保存的片段会自动上传到「${targetLabel ?: "这个接收位置"}」。",
            warning = true,
        )
    } else {
        out += NoticeLine("自动上传是关闭的：之后保存的片段只留在本机，上传要你在片库里逐段确认。")
    }
    return out
}

// ---- 片段与上传记录的可靠关联 ----

enum class ClipStatusTone { LOCAL, PENDING, DONE, PROBLEM }

data class ClipUploadStatus(
    val text: String,
    val tone: ClipStatusTone,
    /** 是否有可查看的上传记录。 */
    val hasRecord: Boolean,
    /**
     * D-105：已上传任务实际送出的文件名（片库卡在「已上传到 X」下补充显示）。
     * 未完成或没有记录文件名时为 null，不用片名/时间推算。
     */
    val uploadedFileName: String? = null,
)

private fun targetLabel(t: UploadTarget?): String {
    if (t == null) return "未验证的接收位置"
    return t.label?.takeIf { it.isNotBlank() } ?: ("目标 " + t.id.take(12) + "…")
}

private fun waitingText(task: UploadTaskEntity): String = when (waitKindOf(task)) {
    UploadWaitKind.DONE -> "已上传"
    UploadWaitKind.FAILED -> "上传失败"
    UploadWaitKind.AUTH_SUSPECT -> "登录失效，已暂停"
    UploadWaitKind.AUTO_UPLOAD_OFF -> "等自动上传开启"
    UploadWaitKind.TARGET_UNCLEAR -> "需要确认接收位置"
    UploadWaitKind.RESULT_UNKNOWN -> "需要确认结果"
    UploadWaitKind.NETWORK_BACKOFF -> "等待网络，自动重试"
    UploadWaitKind.RUNNABLE -> if (task.state == UploadTaskEntity.STATE_UPLOADING) "上传中" else "排队中"
}

/**
 * 片段的上传状态：只认「任务记录里保存的原片 URI == 这段原片 URI」这一种可靠关联。
 * 同名、同大小、相近时间都不作为依据；找不到关联时只说「本机有原片」。
 * 已上传到 A 之后换绑 B：仍如实写已上传到 A，不改写成当前绑定。
 */
fun clipUploadStatus(
    contentUri: String,
    tasks: List<UploadTaskEntity>,
): ClipUploadStatus {
    val related = tasks.filter { it.contentUri == contentUri }
    if (related.isEmpty()) {
        return ClipUploadStatus("本机有原片", ClipStatusTone.LOCAL, hasRecord = false)
    }
    val done = related.filter { it.state == UploadTaskEntity.STATE_DONE }
    val others = related.filter { it.state != UploadTaskEntity.STATE_DONE }
    if (done.isNotEmpty()) {
        val target = targetLabel(done.first().savedTarget())
        val text = if (others.isEmpty()) {
            "已上传到「$target」"
        } else {
            "已上传到「$target」；另有 ${others.size} 项${waitingText(others.first())}"
        }
        return ClipUploadStatus(
            text,
            ClipStatusTone.DONE,
            hasRecord = true,
            uploadedFileName = done.first().fileName.takeIf { it.isNotBlank() },
        )
    }
    val labels = others.map(::waitingText).distinct()
    val text = if (others.size == 1 || labels.size == 1) {
        if (others.size == 1) labels.first() else "${others.size} 项${labels.first()}"
    } else {
        "${others.size} 项：" + labels.joinToString("、")
    }
    val tone = when (waitKindOf(others.first())) {
        UploadWaitKind.FAILED, UploadWaitKind.AUTH_SUSPECT, UploadWaitKind.TARGET_UNCLEAR,
        UploadWaitKind.RESULT_UNKNOWN, UploadWaitKind.AUTO_UPLOAD_OFF,
        -> ClipStatusTone.PROBLEM
        else -> ClipStatusTone.PENDING
    }
    return ClipUploadStatus(text, tone, hasRecord = true)
}

/** 确认卡：按本次是否勾选删除，给出真实的原件去向。 */
fun confirmOriginalLine(deleteChosen: Boolean): NoticeLine =
    if (deleteChosen) {
        NoticeLine("上传成功后将从本机删除这批原件（你已确认）", warning = true)
    } else {
        NoticeLine("原件保留在本机")
    }

/** 上传记录里已完成任务的本机原件实查结果（openInputStream 的结果，不按开关推断）。 */
enum class OriginalPresence { PRESENT, ABSENT, UNKNOWN }

/**
 * D-121 2.2：DONE 任务是否需要用当前 URI 实查本机原件是否仍可读。
 * 已确认删除（DELETED）的行无需再查；删除失败/无法确认保留清理时结论；
 * 历史未落结果的行与「上传后已保留」的行随进入/回前台/清理完成刷新实查。
 */
fun shouldCheckOriginalPresence(state: String, cleanupState: String?): Boolean =
    state == UploadTaskEntity.STATE_DONE &&
        (cleanupState == null || cleanupState == UploadTaskEntity.ORIGINAL_CLEANUP_KEPT)

/**
 * D-121 2.2：上传记录里 DONE 任务的原件状态行。
 * 清理历史用过去时（如「上传后已保留」），当前是否仍在本机只按实查结果；
 * 实查无法确认时不写「已删除」，只有已确认删除才显示「原件：已删除」。
 */
fun doneOriginalLine(cleanupState: String?, presence: OriginalPresence?): NoticeLine = when (cleanupState) {
    UploadTaskEntity.ORIGINAL_CLEANUP_DELETED -> NoticeLine("原件：已删除")
    UploadTaskEntity.ORIGINAL_CLEANUP_KEPT -> when (presence) {
        OriginalPresence.PRESENT -> NoticeLine("原件：在本机（上传后已保留）")
        OriginalPresence.ABSENT -> NoticeLine("原件：已删除（上传后已保留）")
        OriginalPresence.UNKNOWN -> NoticeLine("无法确认原件（上传后已保留）", warning = true)
        null -> NoticeLine("原件：上传后已保留；正在核对本机文件…")
    }
    UploadTaskEntity.ORIGINAL_CLEANUP_FAILED -> NoticeLine("原件删除失败", warning = true)
    UploadTaskEntity.ORIGINAL_CLEANUP_UNKNOWN -> NoticeLine("无法确认原件", warning = true)
    else -> when (presence) {
        OriginalPresence.PRESENT -> NoticeLine("原件：在本机")
        OriginalPresence.ABSENT -> NoticeLine("原件：已删除")
        OriginalPresence.UNKNOWN -> NoticeLine("无法确认原件", warning = true)
        null -> NoticeLine("原件：正在核对本机文件…")
    }
}

/** 上传记录里未完成任务的原件去向：按这条任务入队时确认的去向与全局开关现在是否仍开着。 */
fun taskOriginalLine(task: UploadTaskEntity, deleteAfterUploadNow: Boolean): NoticeLine = when {
    task.deleteOriginalOnSuccess == null ->
        NoticeLine("原件：保留在本机（这条任务没有确认过删除）")
    task.willDeleteOriginal(deleteAfterUploadNow) ->
        NoticeLine("原件：上传成功后会从本机删除（你已确认）", warning = true)
    task.deleteOriginalOnSuccess == true ->
        NoticeLine("原件：保留在本机（「上传成功后删除」已被你关闭）")
    else -> NoticeLine("原件：保留在本机")
}

/** 任务状态码的简短说明（结果弹窗里用；不经过 hold 细分）。 */
fun rawStateText(state: String): String = when (state) {
    UploadTaskEntity.STATE_QUEUED -> "排队中"
    UploadTaskEntity.STATE_UPLOADING -> "上传中"
    UploadTaskEntity.STATE_RETRY_WAIT -> "等待重试"
    UploadTaskEntity.STATE_AUTH_SUSPECT -> "登录失效，已暂停"
    UploadTaskEntity.STATE_UNRESOLVED -> "需要确认"
    UploadTaskEntity.STATE_DONE -> "已上传"
    UploadTaskEntity.STATE_FAILED -> "失败"
    else -> state
}

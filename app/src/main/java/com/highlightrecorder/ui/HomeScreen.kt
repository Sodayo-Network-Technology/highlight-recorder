package com.highlightrecorder.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.highlightrecorder.data.VideoItem
import com.highlightrecorder.data.VideoRepository
import com.highlightrecorder.service.RecordingService
import kotlinx.coroutines.delay

/**
 * 首页：当前状态、现在能保存多长、开始/停止、云盘设备、最近片段、一级导航。
 *
 * D-96：声音来源、自动上传策略、可保存长度、最近片段状态都来自真实设置或服务反馈，
 * 不写死「仅设备声音 / 自动上传关闭 / 仅存本机 / 可保存 30 秒」。
 */
@Composable
fun HomeScreen(
    viewModel: MainViewModel,
    uploadViewModel: UploadViewModel,
    onRequestStartRecording: () -> Unit,
    onGoOnboarding: () -> Unit,
    onGoBinding: () -> Unit,
    onGoSettings: () -> Unit,
    onGoLibrary: () -> Unit,
    onGoUploads: () -> Unit,
    onPlay: (VideoItem) -> Unit,
) {
    val state by viewModel.recordingState.collectAsState()
    val savable by viewModel.savableSeconds.collectAsState()
    val startedAt by viewModel.recordingStartedAtMs.collectAsState()
    val captureAudio by viewModel.captureAudio.collectAsState()
    val lastSaved by viewModel.lastSaved.collectAsState()
    val perms by viewModel.permissions.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val upload by uploadViewModel.settings.collectAsState()
    val pair by uploadViewModel.pairState.collectAsState()
    val tasks by uploadViewModel.tasks.collectAsState()
    val rewind = settings.rewindSeconds
    val saving = state == RecordingService.State.Saving
    val stoppedSaving = state == RecordingService.State.StoppedSaving
    val recording = state == RecordingService.State.Recording || saving

    val context = LocalContext.current
    val repo = remember { VideoRepository(context) }
    var recent by remember { mutableStateOf<VideoItem?>(null) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(Unit) {
        recent = runCatching { repo.listClips().firstOrNull() }.getOrNull()
    }
    // D-96：上传成功后原件按设置被删除时，首页要如实说明，而不是让刚保存的片段悄悄消失
    var removedNotice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(viewModel) {
        viewModel.savedEvents.collect {
            removedNotice = null
            recent = runCatching { repo.listClips().firstOrNull() }.getOrNull()
        }
    }
    LaunchedEffect(tasks) {
        val prev = recent ?: return@LaunchedEffect
        val done = tasks.firstOrNull {
            it.contentUri == prev.uri.toString() &&
                it.state == com.highlightrecorder.upload.db.UploadTaskEntity.STATE_DONE &&
                it.deleteOriginalOnSuccess == true
        } ?: return@LaunchedEffect
        // 以本机实际是否还在为准：删除失败或还没删时不报「已删除」
        val stillThere = runCatching { repo.listClips().any { it.id == prev.id } }.getOrDefault(true)
        if (!stillThere) {
            removedNotice = "刚保存的片段已上传到「${done.targetLabel}」，本机原件已按你的设置删除。"
            recent = runCatching { repo.listClips().firstOrNull() }.getOrNull()
        }
    }
    LaunchedEffect(startedAt, recording) {
        while (recording) {
            nowMs = System.currentTimeMillis()
            delay(1000)
        }
    }

    val uptimeSec = if (startedAt > 0 && recording) ((nowMs - startedAt) / 1000).coerceAtLeast(0) else 0
    val policy = uploadPolicyInfo(
        UploadPolicyInput.of(upload, pair.paired, pair.targetVerified, pair.targetLabel, tasks),
    )
    val serviceOverlay by viewModel.overlayUsable.collectAsState()
    // 悬浮球：系统只在投屏会话期间放行，录制中以服务的实际判定为准，未录制时以权限为准
    val overlayUsable = (if (recording) serviceOverlay else perms.overlay) && !settings.overlayHidden
    val overlayBanner = overlayBannerLine(recording, overlayUsable, settings.overlayHidden)
    // 未录制（含刚停止）时重新读权限：投屏会话期间被临时放行的悬浮窗权限会恢复原状
    LaunchedEffect(recording) {
        if (!recording) viewModel.refreshPermissions()
    }

    Column(modifier = Modifier.fillMaxSize().safeDrawingPadding()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            BrandHeader()

            overlayBanner?.let { banner ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            banner,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        OutlinedButton(onClick = onGoOnboarding) { Text("去开启") }
                    }
                }
            }

            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        modifier = Modifier
                            .size(148.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF172444))
                            .border(
                                width = 3.dp,
                                color = if (recording) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.secondary,
                                shape = CircleShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            val (top, big, bigSize, bottom) = when {
                                saving -> Quad("正在保存", "…", 40.sp, "请稍候")
                                stoppedSaving -> Quad("已停止回录", "…", 40.sp, "正在保存")
                                recording && savable > 0 ->
                                    Quad("正在回录", formatDurationMs(savable * 1000L), 40.sp, "现在可保存")
                                recording -> Quad("正在回录", formatDurationMs(0L), 40.sp, "等待画面")
                                else -> Quad("尚未启动", formatDurationMs(rewind * 1000L), 40.sp, "回录长度")
                            }
                            Text(top, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(big, fontSize = bigSize, fontWeight = FontWeight.SemiBold)
                            Text(bottom, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Spacer(Modifier.height(12.dp))

                    // 声音：开始前按设置说明；录制中按服务实际结果更新
                    val audioLines = if (recording) {
                        captureAudioLines(settings.audioSource, captureAudio)
                    } else {
                        plannedAudioLine(settings.audioSource, perms.mic)
                    }
                    audioLines.forEach { NoticeText(it, center = true) }
                    Spacer(Modifier.height(4.dp))
                    // 上传策略：按真实开关、绑定与队列状态
                    NoticeText(policy.headline, center = true)
                    policy.detail?.let { NoticeText(it, center = true) }
                    policy.unfinished?.let { NoticeText(it, center = true) }

                    Spacer(Modifier.height(6.dp))
                    Text(
                        when {
                            state is RecordingService.State.Error ->
                                "出错：${(state as RecordingService.State.Error).message}"
                            saving -> "正在把最近画面写成片段…"
                            stoppedSaving -> "已停止回录，正在保存刚才的片段…"
                            recording && savable <= 0 -> "已运行 ${formatDurationMs(uptimeSec * 1000L)} · 还没有可保存的画面"
                            recording ->
                                "已运行 ${formatDurationMs(uptimeSec * 1000L)} · 现在保存约 $savable 秒（上限 $rewind 秒）"
                            else -> "开始后持续缓冲最近 $rewind 秒画面"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state is RecordingService.State.Error) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(14.dp))
                    Button(
                        onClick = { if (recording) viewModel.requestStop() else onRequestStartRecording() },
                        // 保存中仍可停止（先停采集、写盘继续）；采集已停的保存收尾阶段不再重复点
                        enabled = !stoppedSaving,
                        colors = if (recording) ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ) else ButtonDefaults.buttonColors(),
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                    ) {
                        Text(
                            when {
                                stoppedSaving -> "正在保存"
                                recording -> "停止回录"
                                else -> "开始回录"
                            },
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = { viewModel.requestSave() },
                        enabled = state == RecordingService.State.Recording && savable > 0,
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                    ) {
                        Text(
                            when {
                                saving -> "正在保存…"
                                stoppedSaving -> "正在保存刚才的片段…"
                                !recording -> "开始后可保存最近 $rewind 秒"
                                savable <= 0 -> "暂无可保存画面"
                                else -> "保存最近 $savable 秒"
                            },
                        )
                    }
                    overlayHintLine(recording, overlayUsable, settings.overlayHidden)?.let { hint ->
                        Text(
                            hint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 6.dp),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }

            Card(
                onClick = onGoBinding,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("云盘设备", fontWeight = FontWeight.Bold)
                        Text(
                            if (pair.paired && pair.targetVerified) {
                                "已绑定 · ${pair.targetLabel ?: "可信岗位"}"
                            } else if (pair.paired) {
                                "已配对，但接收位置未验证"
                            } else {
                                "未绑定也能保存片段"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(20.dp),
                    ) {
                        Text(
                            if (pair.paired) "查看" else "去绑定",
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("最近片段", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Surface(onClick = onGoLibrary, color = Color.Transparent) {
                    Text("查看全部 ›", color = MaterialTheme.colorScheme.secondary)
                }
            }
            val clip = recent
            removedNotice?.let { NoticeText(NoticeLine(it, warning = true)) }
            if (clip != null) {
                val status = clipUploadStatus(clip.uri.toString(), tasks)
                val justSaved = lastSaved?.takeIf { it.uri == clip.uri.toString() }
                Card(
                    onClick = { onPlay(clip) },
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        ClipThumb(clip.uri, modifier = Modifier.size(64.dp, 104.dp))
                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                            Text(formatRecordedAt(clip.dateAddedSec * 1000L), fontWeight = FontWeight.Bold)
                            Text(
                                "${formatDurationMs(clip.durationMs)} · ${formatBytesShort(clip.sizeBytes)}" +
                                    (justSaved?.let { " · 刚保存 %.1f 秒".format(it.durationMs / 1000f) } ?: ""),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                status.text,
                                style = MaterialTheme.typography.bodySmall,
                                color = when (status.tone) {
                                    ClipStatusTone.DONE -> MaterialTheme.colorScheme.primary
                                    ClipStatusTone.PROBLEM -> MaterialTheme.colorScheme.error
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                            if (status.hasRecord) {
                                Text(
                                    "查看上传记录 ›",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.secondary,
                                    // 找不到可靠关联时不去猜：有记录就给出查看入口
                                    modifier = Modifier.clickable { onGoUploads() },
                                )
                            } else {
                                Text("点按在应用内回看", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            } else {
                Text("还没有片段；开始回录后保存一段。", style = MaterialTheme.typography.bodySmall)
            }
        }

        SodayoBottomBar(
            current = "home",
            onHome = {},
            onLibrary = onGoLibrary,
            onUploads = onGoUploads,
            onSettings = onGoSettings,
        )
    }
}

private data class Quad(val top: String, val big: String, val bigSize: androidx.compose.ui.unit.TextUnit, val bottom: String)

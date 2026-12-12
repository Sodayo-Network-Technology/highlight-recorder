package com.highlightrecorder.ui

import androidx.compose.foundation.background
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.highlightrecorder.data.SettingsHolder
import com.highlightrecorder.data.VideoItem
import com.highlightrecorder.data.VideoRepository
import com.highlightrecorder.service.RecordingService
import kotlinx.coroutines.delay

/**
 * D-95 首页：当前状态、可保存时长、开始/停止、云盘设备、最近片段、一级导航。
 * 默认只存本机；系统录屏授权只在点「开始回录」时请求。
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
    val buffered by viewModel.bufferedSeconds.collectAsState()
    val startedAt by viewModel.recordingStartedAtMs.collectAsState()
    val perms by viewModel.permissions.collectAsState()
    val pair by uploadViewModel.pairState.collectAsState()
    val recording = state == RecordingService.State.Recording || state == RecordingService.State.Saving
    val rewind = SettingsHolder.current.rewindSeconds

    val context = LocalContext.current
    val repo = remember { VideoRepository(context) }
    var recent by remember { mutableStateOf<VideoItem?>(null) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(Unit) {
        recent = runCatching { repo.listClips().firstOrNull() }.getOrNull()
    }
    LaunchedEffect(viewModel) {
        viewModel.savedEvents.collect {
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
    val bufferedShown = buffered.coerceIn(0, rewind)

    Column(modifier = Modifier.fillMaxSize().safeDrawingPadding()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            BrandHeader()

            if (!perms.overlay) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "未开启悬浮窗：可从本页保存；开启后游戏中也显示悬浮球。",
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
                            Text(
                                if (recording) "正在回录" else "尚未启动",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                formatDurationMs(rewind * 1000L),
                                fontSize = 40.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                if (recording) "可保存" else "回录长度",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "整个屏幕 · 仅设备声音 · 自动上传关闭",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        when (state) {
                            is RecordingService.State.Saving -> "正在保存… 请稍候"
                            is RecordingService.State.Error -> "出错：${(state as RecordingService.State.Error).message}"
                            else -> if (recording)
                                "已运行 ${formatDurationMs(uptimeSec * 1000L)} · 内部缓冲 ${bufferedShown} 秒 · 可保存最近 $rewind 秒"
                            else
                                "保存后仅留在本机；需要时在片库手动上传"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(14.dp))
                    Button(
                        onClick = { if (recording) viewModel.requestStop() else onRequestStartRecording() },
                        colors = if (recording) ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ) else ButtonDefaults.buttonColors(),
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                    ) { Text(if (recording) "停止回录" else "开始回录") }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = { viewModel.requestSave() },
                        enabled = recording,
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                    ) { Text("保存最近 ${rewind} 秒") }
                    if (recording) {
                        Text(
                            "长按悬浮球也可停止；单击悬浮球保存。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 6.dp),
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
            if (clip != null) {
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
                                "${formatDurationMs(clip.durationMs)} · ${formatBytesShort(clip.sizeBytes)} · 仅存本机",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                "点按在应用内回看",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text("›", fontSize = 22.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            } else {
                Text("还没有片段；开始回录后点悬浮球保存。", style = MaterialTheme.typography.bodySmall)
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

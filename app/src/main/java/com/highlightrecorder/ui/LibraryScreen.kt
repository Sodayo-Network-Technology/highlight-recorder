package com.highlightrecorder.ui

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.highlightrecorder.data.VideoItem
import com.highlightrecorder.data.VideoRepository
import com.highlightrecorder.upload.AndroidUploadRuntime
import com.highlightrecorder.upload.ConfirmedUploadTarget
import com.highlightrecorder.upload.Deps
import com.highlightrecorder.upload.ManualUploadOutcome
import com.highlightrecorder.upload.ManualUploadReject
import com.highlightrecorder.upload.ManualUploadRequest
import com.highlightrecorder.upload.ManualUploadService
import kotlinx.coroutines.launch

/**
 * D-95 片库：应用内回放、代表帧缩略图、未绑定直接去绑定并返回原片、
 * 已绑定目标确认；原件保留，取消不发送，目标变化不静默改投。
 */
@Composable
fun LibraryScreen(
    onBack: () -> Unit,
    onGoTrash: () -> Unit,
    onSettings: () -> Unit,
    onUploads: () -> Unit,
    onPlay: (VideoItem) -> Unit,
    onGoBinding: (VideoItem) -> Unit,
    onQueued: () -> Unit,
    initialUploadUri: String? = null,
    onInitialConsumed: () -> Unit = {},
) {
    val context = LocalContext.current
    val compact = LocalConfiguration.current.screenHeightDp < 600
    val repo = remember { VideoRepository(context) }
    val scope = rememberCoroutineScope()
    var clips by remember { mutableStateOf<List<VideoItem>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var pendingTrash by remember { mutableStateOf<List<VideoItem>?>(null) }
    var pendingUpload by remember { mutableStateOf<List<VideoItem>?>(null) }
    var uploadBusy by remember { mutableStateOf(false) }
    val selectionMode = selected.isNotEmpty()
    val trashDays = com.highlightrecorder.data.SettingsHolder.current.trashAutoDeleteDays

    fun refresh() {
        scope.launch {
            repo.purgeExpired(trashDays)
            clips = repo.listClips()
            loaded = true
            selected = emptySet()
        }
    }

    LaunchedEffect(Unit) { refresh() }

    // 从绑定页返回：自动打开刚才那一段的确认卡（此时已有新目标，仍未发送）。
    LaunchedEffect(initialUploadUri, clips, loaded) {
        if (initialUploadUri != null && loaded) {
            val item = clips.firstOrNull { it.uri.toString() == initialUploadUri }
            if (item != null) {
                pendingUpload = listOf(item)
            }
            onInitialConsumed()
        }
    }

    fun share(items: List<VideoItem>) {
        if (items.isEmpty()) return
        val intent = if (items.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, items.first().uri)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "video/mp4"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(items.map { it.uri }))
            }
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { context.startActivity(Intent.createChooser(intent, "分享片段")) }
            .onFailure { Toast.makeText(context, "没有可分享的应用", Toast.LENGTH_SHORT).show() }
    }

    fun trashItems(items: List<VideoItem>) {
        scope.launch {
            var ok = 0
            items.forEach { item -> runCatching { if (repo.moveToTrash(item)) ok++ } }
            Toast.makeText(context, "已移入回收站 $ok / ${items.size} 个", Toast.LENGTH_SHORT).show()
            refresh()
        }
    }

    fun submitUpload(items: List<VideoItem>, snapshot: com.highlightrecorder.upload.PairedUploadSnapshot) {
        uploadBusy = true
        val confirmed = ConfirmedUploadTarget.of(snapshot.target)
        scope.launch {
            val service = ManualUploadService(AndroidUploadRuntime(context, Deps.get(context)))
            var queued = 0
            var tracked = 0
            var done = 0
            var changed = 0
            var unpaired = 0
            var failed = 0
            for (item in items) {
                val outcome = service.enqueue(
                    ManualUploadRequest(
                        contentUri = item.uri.toString(),
                        displayName = item.name,
                        sizeBytes = item.sizeBytes,
                        durationMs = item.durationMs,
                        clipRecordedAtMs = item.dateAddedSec.takeIf { it > 0L }?.times(1000L),
                        confirmed = confirmed,
                    ),
                )
                when (outcome) {
                    is ManualUploadOutcome.Queued -> queued++
                    is ManualUploadOutcome.AlreadyDone -> done++
                    is ManualUploadOutcome.AlreadyTracked -> tracked++
                    is ManualUploadOutcome.Rejected -> when (outcome.reason) {
                        ManualUploadReject.TARGET_CHANGED -> changed++
                        ManualUploadReject.NOT_PAIRED, ManualUploadReject.TARGET_UNUSABLE -> unpaired++
                    }
                    is ManualUploadOutcome.Failed -> failed++
                }
            }
            uploadBusy = false
            pendingUpload = null
            val parts = buildList {
                if (queued > 0) add("已加入上传记录 $queued")
                if (tracked > 0) add("已在队列 $tracked")
                if (done > 0) add("已上传过 $done")
                if (changed > 0) add("接收位置已变化 $changed，本次未发送")
                if (unpaired > 0) add("未绑定 $unpaired，未发送")
                if (failed > 0) add("失败 $failed")
            }.joinToString("，").ifEmpty { "没有可上传的片段" }
            Toast.makeText(context, parts, Toast.LENGTH_LONG).show()
            if (queued > 0 || tracked > 0) onQueued()
            if (changed > 0 && queued == 0) {
                pendingUpload = items // 重新展示当前目标，让本人再确认
            }
        }
    }

    pendingUpload?.let { items ->
        val deps = remember(items) { Deps.get(context) }
        val snapshot = remember(items, pendingUpload) { deps.tokenStore.uploadSnapshot() }
        val hadCredential = remember(items, pendingUpload) { deps.tokenStore.hasCredentialRecord() }
        val first = items.firstOrNull()
        AlertDialog(
            onDismissRequest = { if (!uploadBusy) pendingUpload = null },
            title = {
                Text(if (items.size > 1) "确认上传 ${items.size} 个片段" else "确认上传 1 个片段")
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (first != null) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            ClipThumb(first.uri, modifier = Modifier.size(56.dp, 92.dp), showPlay = false)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(formatRecordedAt(first.dateAddedSec * 1000L), fontWeight = FontWeight.Bold)
                                Text(
                                    "整段 · ${formatDurationMs(first.durationMs)} · ${formatBytesShort(first.sizeBytes)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    if (snapshot == null) {
                        Text(
                            if (hadCredential) {
                                "已配对，但服务端没有返回可信接收位置。为避免误投，本次不会上传；请重新绑定或联系管理员核对岗位。片段仍在本机。"
                            } else {
                                "尚未绑定设备。片段仍在本机；绑定完成后会回到这里，由你确认是否上传。"
                            },
                        )
                    } else {
                        Text("接收位置", fontWeight = FontWeight.Bold)
                        TargetFacts(
                            base = snapshot.target.base,
                            deviceName = snapshot.deviceName,
                            position = snapshot.target.label,
                            targetId = snapshot.target.id,
                        )
                        Text(
                            "原件保留在本机；上传成功后还需到 OA 的业务记录中关联并提交。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (snapshot.deviceName.isNullOrBlank()) {
                            Text(
                                "这台手机的配对记录没有设备名称；不影响目标校验。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                if (snapshot == null) {
                    TextButton(enabled = !uploadBusy, onClick = {
                        pendingUpload = null
                        first?.let(onGoBinding)
                    }) { Text("去绑定") }
                } else {
                    TextButton(enabled = !uploadBusy, onClick = { submitUpload(items, snapshot) }) {
                        Text(if (uploadBusy) "上传中…" else "确认上传")
                    }
                }
            },
            dismissButton = {
                TextButton(enabled = !uploadBusy, onClick = { pendingUpload = null }) {
                    Text(if (snapshot == null) "留在本机" else "取消，保留片段")
                }
            },
        )
    }

    pendingTrash?.let { items ->
        AlertDialog(
            onDismissRequest = { pendingTrash = null },
            title = { Text(if (items.size > 1) "删除 ${items.size} 个视频?" else "删除该视频?") },
            text = {
                Text("将移入回收站，${trashDays} 天后自动彻底删除，期间可在回收站恢复。")
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingTrash = null
                    trashItems(items)
                }) { Text("移入回收站", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { pendingTrash = null }) { Text("取消") } },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(horizontal = if (compact) 12.dp else 20.dp, vertical = if (compact) 8.dp else 14.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp),
    ) {
        if (selectionMode) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "已选 ${selected.size} 项",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = {
                    selected = if (selected.size == clips.size) emptySet() else clips.map { it.id }.toSet()
                }) { Text(if (selected.size == clips.size) "取消全选" else "全选") }
                TextButton(enabled = !uploadBusy, onClick = {
                    pendingUpload = clips.filter { it.id in selected }
                }) { Text("上传") }
                TextButton(onClick = { share(clips.filter { it.id in selected }) }) { Text("分享") }
                TextButton(onClick = { pendingTrash = clips.filter { it.id in selected } }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
                TextButton(onClick = { selected = emptySet() }) { Text("退出") }
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("片库", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
                TextButton(onClick = onGoTrash) { Text("回收站") }
                TextButton(onClick = { refresh() }) { Text("刷新") }
            }
        }

        if (loaded && clips.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("还没有本机片段；回录中点悬浮球保存一个。")
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f),
            ) {
                items(clips, key = { it.id }) { item ->
                    ClipRow(
                        item = item,
                        compact = compact,
                        selectionMode = selectionMode,
                        checked = item.id in selected,
                        onClick = {
                            if (selectionMode) {
                                selected = if (item.id in selected) selected - item.id else selected + item.id
                            } else {
                                onPlay(item)
                            }
                        },
                        onLongClick = { if (!selectionMode) selected = setOf(item.id) },
                        onShare = { share(listOf(item)) },
                        onUpload = { pendingUpload = listOf(item) },
                        onDelete = { pendingTrash = listOf(item) },
                    )
                }
            }
        }

        SodayoBottomBar(
            current = "library",
            onHome = onBack,
            onLibrary = {},
            onUploads = onUploads,
            onSettings = onSettings,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ClipRow(
    item: VideoItem,
    compact: Boolean,
    selectionMode: Boolean,
    checked: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onShare: () -> Unit,
    onUpload: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        colors = if (checked) {
            CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
        } else {
            CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        },
        modifier = Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selectionMode) {
                Checkbox(checked = checked, onCheckedChange = { onClick() })
            }
            ClipThumb(
                item.uri,
                modifier = Modifier.size(if (compact) 52.dp else 64.dp, if (compact) 84.dp else 104.dp),
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 10.dp),
            ) {
                Text(item.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                Text(
                    "${formatRecordedAt(item.dateAddedSec * 1000L)} · ${formatDurationMs(item.durationMs)} · ${formatBytesShort(item.sizeBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!selectionMode) {
                    Row {
                        TextButton(onClick = onShare) { Text("分享") }
                        TextButton(onClick = onUpload) { Text("上传") }
                        TextButton(onClick = onDelete) { Text("删除", color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
        }
    }
}

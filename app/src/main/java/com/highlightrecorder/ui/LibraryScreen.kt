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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.highlightrecorder.R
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
 * 片库：应用内回放、代表帧缩略图、可靠的上传状态、未绑定直接去绑定并带回**整组**选片、
 * 已绑定目标确认。原件去向按确认卡上的真实选择；取消、返回、旋转都不会上传。
 */
@Composable
fun LibraryScreen(
    uploadViewModel: UploadViewModel,
    onBack: () -> Unit,
    onGoTrash: () -> Unit,
    onSettings: () -> Unit,
    onUploads: () -> Unit,
    onPlay: (VideoItem) -> Unit,
    onGoBinding: (List<VideoItem>) -> Unit,
    initialUploadUris: List<String>? = null,
    onInitialConsumed: () -> Unit = {},
) {
    val context = LocalContext.current
    val compact = LocalConfiguration.current.screenHeightDp < 600
    val repo = remember { VideoRepository(context) }
    val scope = rememberCoroutineScope()
    val tasks by uploadViewModel.tasks.collectAsState()
    val upload by uploadViewModel.settings.collectAsState()
    var clips by remember { mutableStateOf<List<VideoItem>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    // 选中的片段按选择顺序保存（多选去绑定往返后仍是同一组、同一顺序）
    var selectedOrder by rememberSaveable(stateSaver = SelectionOrderSaver) {
        mutableStateOf<List<Long>>(emptyList())
    }
    val selected = selectedOrder.toSet()
    var pendingTrash by remember { mutableStateOf<List<VideoItem>?>(null) }
    var pendingUpload by remember { mutableStateOf<List<VideoItem>?>(null) }
    var missingOnReturn by remember { mutableIntStateOf(0) }
    var uploadBusy by remember { mutableStateOf(false) }
    var uploadResults by remember { mutableStateOf<UploadResults?>(null) }
    val selectionMode = selected.isNotEmpty()
    val trashDays = com.highlightrecorder.data.SettingsHolder.current.trashAutoDeleteDays

    fun refresh() {
        scope.launch {
            repo.purgeExpired(trashDays)
            clips = repo.listClips()
            loaded = true
            selectedOrder = selectedOrder.filter { id -> clips.any { it.id == id } }
        }
    }

    LaunchedEffect(Unit) { refresh() }

    // 从绑定页返回：带回整组选片（保持顺序），重新打开确认卡；缺的片段如实说明。
    LaunchedEffect(initialUploadUris, loaded) {
        val uris = initialUploadUris ?: return@LaunchedEffect
        if (!loaded) return@LaunchedEffect
        val wanted = uris.map(String::trim).filter(String::isNotEmpty).distinct()
        val found = wanted.mapNotNull { uri -> clips.firstOrNull { it.uri.toString() == uri } }
        missingOnReturn = wanted.size - found.size
        if (found.isNotEmpty()) pendingUpload = found
        else if (wanted.isNotEmpty()) Toast.makeText(context, "刚才选的片段已不在本机，没有可上传的内容", Toast.LENGTH_LONG).show()
        onInitialConsumed()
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

    /** 把每一段的结果分别记下来（部分成功时逐段反馈，不只给一个总数）。 */
    fun resultText(outcome: ManualUploadOutcome): String = when (outcome) {
        // D-105：结果卡同时给出这次任务的待上传文件名（就是实际送出的名字）。
        is ManualUploadOutcome.Queued -> buildString {
            append(context.getString(R.string.library_result_queued_with_file_name, outcome.fileName))
            if (outcome.otherTargetTaskCount > 0) {
                append("（此前有 ${outcome.otherTargetTaskCount} 项送往其他接收位置）")
            }
        }
        is ManualUploadOutcome.AlreadyDone -> "这个接收位置上已上传过，不重复发送"
        is ManualUploadOutcome.AlreadyTracked -> "记录里已有这一段（${rawStateText(outcome.state)}），不重复加入"
        is ManualUploadOutcome.Rejected -> when (outcome.reason) {
            ManualUploadReject.TARGET_CHANGED -> "接收位置已变化，本次未发送"
            ManualUploadReject.NOT_PAIRED -> "还没绑定设备，本次未发送"
            ManualUploadReject.TARGET_UNUSABLE -> "接收位置未验证，本次未发送"
        }
        is ManualUploadOutcome.Failed -> "失败：${outcome.message}"
    }

    fun submitUpload(items: List<VideoItem>, snapshot: com.highlightrecorder.upload.PairedUploadSnapshot, deleteChosen: Boolean) {
        uploadBusy = true
        val confirmed = ConfirmedUploadTarget.of(snapshot.target)
        scope.launch {
            val service = ManualUploadService(AndroidUploadRuntime(context, Deps.get(context)))
            val results = ArrayList<Pair<VideoItem, String>>(items.size)
            var targetChanged = 0
            var queued = 0
            for (item in items) {
                val outcome = service.enqueue(
                    ManualUploadRequest(
                        contentUri = item.uri.toString(),
                        displayName = item.name,
                        sizeBytes = item.sizeBytes,
                        durationMs = item.durationMs,
                        clipRecordedAtMs = item.dateAddedSec.takeIf { it > 0L }?.times(1000L),
                        confirmed = confirmed,
                        // 原件去向随这次确认固定：只有勾选了才可能删除
                        deleteOriginalOnSuccess = deleteChosen,
                    ),
                )
                if (outcome is ManualUploadOutcome.Queued) queued++
                if (outcome is ManualUploadOutcome.Rejected && outcome.reason == ManualUploadReject.TARGET_CHANGED) targetChanged++
                results += item to resultText(outcome)
            }
            uploadBusy = false
            pendingUpload = null
            selectedOrder = emptyList()
            uploadResults = UploadResults(results, anyTargetChanged = targetChanged > 0, anyQueued = queued > 0)
        }
    }

    pendingUpload?.let { items ->
        val deps = remember(items) { Deps.get(context) }
        // 弹窗打开时取一次配对快照；用户确认的就是弹窗里显示的这个目标
        val snapshot = remember(items) { deps.tokenStore.uploadSnapshot() }
        val hadCredential = remember(items) { deps.tokenStore.hasCredentialRecord() }
        // 「删除原件」默认不勾选；只有用户逐次勾选，这批任务才可能删除原件
        var deleteChosen by remember(items) { mutableStateOf(false) }
        val totalBytes = items.sumOf { it.sizeBytes }
        val totalMs = items.sumOf { it.durationMs }

        AlertDialog(
            onDismissRequest = { if (!uploadBusy) pendingUpload = null },
            title = {
                Text(if (items.size > 1) "确认上传 ${items.size} 个片段" else "确认上传 1 个片段")
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (missingOnReturn > 0) {
                        NoticeText(
                            NoticeLine(
                                "刚才选的片段里有 $missingOnReturn 段已不在本机，不在本次上传中；请重新确认下面这 ${items.size} 段。",
                                warning = true,
                            ),
                        )
                    }
                    Column(
                        modifier = Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items.forEach { item ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                ClipThumb(item.uri, modifier = Modifier.size(44.dp, 72.dp), showPlay = false)
                                Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                    Text(formatRecordedAt(item.dateAddedSec * 1000L), fontWeight = FontWeight.Bold)
                                    Text(
                                        "整段 · ${formatDurationMs(item.durationMs)} · ${formatBytesShort(item.sizeBytes)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                    if (items.size > 1) {
                        Text(
                            "共 ${items.size} 段 · ${formatDurationMs(totalMs)} · ${formatBytesShort(totalBytes)} · 整段上传",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    if (snapshot == null) {
                        Text(
                            if (hadCredential) {
                                "已配对，但服务端没有返回可信接收位置。为避免误投，本次不会上传；请重新绑定或联系管理员核对岗位。片段仍在本机。"
                            } else {
                                "还没绑定设备。片段仍在本机；绑定完成后会回到这里，由你确认是否上传。"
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
                        Spacer(Modifier.height(2.dp))
                        if (upload.deleteAfterUpload) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = deleteChosen, onCheckedChange = { deleteChosen = it })
                                Text(
                                    "我确认：这 ${items.size} 段上传成功后从本机删除原件",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                        NoticeText(confirmOriginalLine(deleteChosen))
                        Text(
                            "上传完成后还需到 OA 的业务记录中关联并提交。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                if (snapshot == null) {
                    TextButton(enabled = !uploadBusy, onClick = {
                        pendingUpload = null
                        onGoBinding(items)
                    }) { Text("去绑定") }
                } else {
                    TextButton(enabled = !uploadBusy, onClick = { submitUpload(items, snapshot, deleteChosen) }) {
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

    uploadResults?.let { results ->
        AlertDialog(
            onDismissRequest = { uploadResults = null },
            title = { Text("上传结果") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    results.rows.forEach { (item, text) ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            ClipThumb(item.uri, modifier = Modifier.size(40.dp, 64.dp), showPlay = false)
                            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                Text(formatRecordedAt(item.dateAddedSec * 1000L), fontWeight = FontWeight.Bold)
                                Text(text, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    if (results.anyTargetChanged) {
                        NoticeText(
                            NoticeLine(
                                "接收位置与刚才确认的不同：这些片段没有发送。请重新点「上传」核对接收位置后再确认。",
                                warning = true,
                            ),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    uploadResults = null
                    refresh()
                    onUploads()
                }) { Text("查看上传记录") }
            },
            dismissButton = {
                TextButton(onClick = {
                    uploadResults = null
                    refresh()
                }) { Text("留在片库") }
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
                    selectedOrder = if (selected.size == clips.size) emptyList() else clips.map { it.id }
                }) { Text(if (selected.size == clips.size) "取消全选" else "全选") }
                TextButton(enabled = !uploadBusy, onClick = {
                    pendingUpload = selectedOrder.mapNotNull { id -> clips.firstOrNull { it.id == id } }
                }) { Text("上传") }
                TextButton(onClick = { share(selectedOrder.mapNotNull { id -> clips.firstOrNull { it.id == id } }) }) { Text("分享") }
                TextButton(onClick = { pendingTrash = selectedOrder.mapNotNull { id -> clips.firstOrNull { it.id == id } } }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
                TextButton(onClick = { selectedOrder = emptyList() }) { Text("退出") }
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
                Text("还没有本机片段；回录中保存一段。")
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f),
            ) {
                items(clips, key = { it.id }) { item ->
                    ClipRow(
                        item = item,
                        status = clipUploadStatus(item.uri.toString(), tasks),
                        compact = compact,
                        selectionMode = selectionMode,
                        checked = item.id in selected,
                        onClick = {
                            if (selectionMode) {
                                selectedOrder = if (item.id in selected) selectedOrder - item.id else selectedOrder + item.id
                            } else {
                                onPlay(item)
                            }
                        },
                        onLongClick = { if (!selectionMode) selectedOrder = listOf(item.id) },
                        onShare = { share(listOf(item)) },
                        onUpload = {
                            missingOnReturn = 0
                            pendingUpload = listOf(item)
                        },
                        onDelete = { pendingTrash = listOf(item) },
                        onRecords = onUploads,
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

/** 选片顺序跨旋转保留（只存片段 id，不存路径或内容）。 */
private val SelectionOrderSaver = listSaver<List<Long>, Long>(
    save = { it },
    restore = { it },
)

/** 一次「确认上传」的逐段结果；anyTargetChanged 时提示重新核对接收位置。 */
private data class UploadResults(
    val rows: List<Pair<VideoItem, String>>,
    val anyTargetChanged: Boolean,
    val anyQueued: Boolean,
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ClipRow(
    item: VideoItem,
    status: ClipUploadStatus,
    compact: Boolean,
    selectionMode: Boolean,
    checked: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onShare: () -> Unit,
    onUpload: () -> Unit,
    onDelete: () -> Unit,
    onRecords: () -> Unit,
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
                Text(
                    status.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = when (status.tone) {
                        ClipStatusTone.DONE -> MaterialTheme.colorScheme.primary
                        ClipStatusTone.PROBLEM -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                // D-105：已上传的片库卡补上实际送出的文件名；可选中、不截断。
                status.uploadedFileName?.let { fileName ->
                    SelectionContainer {
                        Text(
                            stringResource(R.string.library_uploaded_file_name, fileName),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.semantics {
                                contentDescription = "上传时文件名：$fileName"
                            },
                        )
                    }
                }
                if (!selectionMode) {
                    Row {
                        TextButton(onClick = onShare) { Text("分享") }
                        TextButton(onClick = onUpload) { Text("上传") }
                        TextButton(onClick = onDelete) { Text("删除", color = MaterialTheme.colorScheme.error) }
                        if (status.hasRecord) {
                            TextButton(onClick = onRecords) { Text("记录") }
                        }
                    }
                }
            }
        }
    }
}

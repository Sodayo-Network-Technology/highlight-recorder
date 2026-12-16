package com.highlightrecorder.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.annotation.StringRes
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.highlightrecorder.R
import com.highlightrecorder.upload.UploadSettings
import com.highlightrecorder.upload.UploadTarget
import com.highlightrecorder.upload.UploadWaitKind
import com.highlightrecorder.upload.queueStateSubtitle
import com.highlightrecorder.upload.savedTarget
import com.highlightrecorder.upload.waitKindOf
import com.highlightrecorder.upload.db.UploadTaskEntity

/** 上传队列:任务状态一览(管理层可一眼看出谁没传),支持手动重试与清除记录。 */
@Composable
fun UploadScreen(viewModel: UploadViewModel, onBack: () -> Unit) {
    val tasks by viewModel.tasks.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val pair by viewModel.pairState.collectAsState()
    val retargetNotice by viewModel.retargetNotice.collectAsState()
    val currentTarget = viewModel.currentTarget()
    val context = LocalContext.current
    // D-121 2.2：回到前台时刷新已完成行的当前原件可读性（只随生命周期事件，不高频轮询）
    var presenceRefresh by remember { mutableStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) presenceRefresh += 1
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // PATCH-APK-03：改投结果提示（成功/冲突/无目标）
    LaunchedEffect(retargetNotice) {
        retargetNotice?.let {
            android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_SHORT).show()
            viewModel.clearRetargetNotice()
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Text("上传记录", style = MaterialTheme.typography.headlineSmall)
        }
        item {
            Text(
                "上传完成后仍需回到 OA 的业务记录中关联并提交。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item {
            Text(
                when {
                    !settings.enabled -> "自动上传关闭：保存的片段不会自动上传，可在片库手动选择。"
                    !settings.serverUrlValid -> "云盘地址未配置或无效；请先完成设备绑定。"
                    !pair.paired ->
                        "尚未绑定设备；请从首页或设置进入「设备绑定」。"
                    !pair.targetVerified ->
                        "已配对，但服务端没有返回可信接收位置；上传会被阻止，请重新核对岗位。"
                    else -> buildString {
                        append("保存成功后自动上传到已绑定接收位置（${pair.targetLabel ?: "可信岗位"}）。")
                        append(if (settings.wifiOnly) "仅 Wi-Fi 上传。" else "移动网络下也会上传。")
                        if (settings.deleteAfterUpload) append("上传成功后会删除本机原件。")
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (tasks.isEmpty()) {
            item {
                Text(
                    "暂无上传任务",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 24.dp),
                )
            }
        }

        items(tasks, key = { it.clientUploadId }) { task ->
            TaskCard(
                task,
                currentTarget = currentTarget,
                deleteAfterUploadNow = settings.deleteAfterUpload,
                presenceRefresh = presenceRefresh,
                onRetry = { viewModel.retry(task.clientUploadId) },
                onRetarget = { old, new -> viewModel.retarget(task.clientUploadId, old, new) },
                onRemove = { viewModel.remove(task.clientUploadId) },
            )
        }

        item {
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
                Text("返回")
            }
        }
    }
}

@Composable
private fun TaskCard(
    task: UploadTaskEntity,
    currentTarget: UploadTarget?,
    deleteAfterUploadNow: Boolean,
    presenceRefresh: Int,
    onRetry: () -> Unit,
    onRetarget: (UploadTarget?, UploadTarget) -> Unit,
    onRemove: () -> Unit,
) {
    var confirmRemove by rememberSaveable { mutableStateOf(false) }
    var confirmRetarget by rememberSaveable { mutableStateOf(false) }
    // PATCH-APK-03b：弹窗打开时冻结旧/新目标；确认只提交用户看到的这一份。
    var frozenOld by remember { mutableStateOf<UploadTarget?>(null) }
    var frozenNew by remember { mutableStateOf<UploadTarget?>(null) }
    val saved = task.savedTarget()
    val context = LocalContext.current
    // D-105：只有用户点击「复制文件名」时才写系统剪贴板，且只写这一个名称。
    val systemClipboard = LocalClipboardManager.current
    val textClipboard = remember(systemClipboard) {
        TextClipboard { _, text -> systemClipboard.setText(AnnotatedString(text)) }
    }
    val copiedToast = stringResource(R.string.upload_copy_file_name_done)
    // 已完成任务的原件是否还在本机：真实查询文件是否存在（不按历史开关猜）。
    // D-120 #6：清理完成后 UploadTaskRunner 会把结果写回 originalCleanupState，
    // Room Flow 推送新行 → key 变化 → 自动刷新，无需重进页面；不再据此推断开关。
    // D-121 2.2：KEPT 只表示清理时的历史决定，当前是否仍可读仍需实查；
    // 进入页面（新组合）、清理结果更新、回到前台时刷新。
    var originalPresent by remember(task.clientUploadId, task.contentUri) {
        mutableStateOf<OriginalPresence?>(null)
    }
    LaunchedEffect(
        task.clientUploadId,
        task.contentUri,
        task.state,
        task.originalCleanupState,
        presenceRefresh,
    ) {
        if (shouldCheckOriginalPresence(task.state, task.originalCleanupState)) {
            originalPresent = withContext(Dispatchers.IO) {
                try {
                    val stream = context.contentResolver.openInputStream(android.net.Uri.parse(task.contentUri))
                    if (stream == null) OriginalPresence.ABSENT
                    else stream.use { OriginalPresence.PRESENT }
                } catch (e: java.io.FileNotFoundException) {
                    OriginalPresence.ABSENT
                } catch (e: Exception) {
                    OriginalPresence.UNKNOWN
                }
            }
        }
    }
    // 结果不明(可能已在原目标落件)且原目标不是当前绑定:没有原目标的凭据,无法核实,
    // 因此不提供改投——改投可能造成重复上传。由用户切回原绑定后核对,或清除记录。
    val unknownResult = waitKindOf(task) == UploadWaitKind.RESULT_UNKNOWN
    val unverifiableResult = unknownResult && currentTarget != null &&
        (saved == null || !saved.matches(currentTarget))
    // 目标未验证/已变化且不在上传中/已完成 → 提供逐项确认改投
    val needsRetarget = task.state != UploadTaskEntity.STATE_DONE &&
        task.state != UploadTaskEntity.STATE_UPLOADING &&
        currentTarget != null &&
        !unverifiableResult &&
        (saved == null || !saved.matches(currentTarget))
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.weight(1f))
                // 状态与颜色按持久化的 state/hold 分类(五种等待原因彼此独立)
                val statusColor = when (waitKindOf(task)) {
                    UploadWaitKind.DONE -> MaterialTheme.colorScheme.primary
                    UploadWaitKind.FAILED -> MaterialTheme.colorScheme.error
                    UploadWaitKind.AUTH_SUSPECT -> MaterialTheme.colorScheme.error
                    UploadWaitKind.TARGET_UNCLEAR -> MaterialTheme.colorScheme.error
                    UploadWaitKind.RESULT_UNKNOWN -> MaterialTheme.colorScheme.error
                    UploadWaitKind.AUTO_UPLOAD_OFF -> MaterialTheme.colorScheme.onSurfaceVariant
                    UploadWaitKind.NETWORK_BACKOFF -> MaterialTheme.colorScheme.tertiary
                    UploadWaitKind.RUNNABLE ->
                        if (task.state == UploadTaskEntity.STATE_UPLOADING) {
                            MaterialTheme.colorScheme.tertiary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                }
                Text(
                    stringResource(uploadStatusTextRes(task)),
                    color = statusColor,
                    style = MaterialTheme.typography.labelLarge,
                )
            }

            // D-105：文件名是第一识别信息。DONE 显示实际送出的「上传时文件名」；
            // 待传/上传中/重试/暂停/失败/结果未确认只显示「待上传文件名」。
            if (task.state == UploadTaskEntity.STATE_DONE) {
                val doneFileName = displayFileName(task)
                Text(
                    stringResource(
                        if (doneFileName == null) R.string.upload_done_guidance_missing_name
                        else R.string.upload_done_guidance,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                DisplayFileNameBlock(
                    labelRes = uploadFileNameLabelRes(task),
                    fileName = doneFileName,
                )
            } else {
                DisplayFileNameBlock(
                    labelRes = uploadFileNameLabelRes(task),
                    fileName = displayFileName(task),
                )
            }

            val progress = if (task.sizeBytes > 0) {
                "${task.uploadedBytes * 100 / task.sizeBytes}%"
            } else {
                "-"
            }
            val detail = buildString {
                append(formatBytes(task.sizeBytes))
                if (task.state == UploadTaskEntity.STATE_UPLOADING || task.state == UploadTaskEntity.STATE_RETRY_WAIT) {
                    append(" · 已传 $progress")
                    task.totalParts?.let { append("(${task.uploadedParts}/$it 片)") }
                }
                // 不再显示具体重试时刻——repo 的 nextRetryAt（1s→64s+jitter）
                // 与 WorkManager 真实指数退避（30s 起）不一致，显示确定时间是误导源；
                // 改为次数进度由状态行呈现
                queueStateSubtitle(task).takeIf { it.isNotEmpty() }?.let {
                    append(" · $it")
                }
                append(" · ${formatTime(task.recordedAt)}")
            }
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            // D-96：每条任务如实显示发往哪里、原件会怎样
            // D-105：接收位置只决定文件保存到哪里，明示它不是审核人。
            Text(
                stringResource(R.string.upload_receive_location, targetText(saved)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // 已完成的任务：按本机文件的真实是否存在说明（不按当时的开关推断）；
            // 未完成的任务：按这条任务入队时确认的去向说明。
            val originalLine = if (task.state == UploadTaskEntity.STATE_DONE) {
                doneOriginalLine(task.originalCleanupState, originalPresent)
            } else {
                taskOriginalLine(task, deleteAfterUploadNow)
            }
            Text(originalLine.text, style = MaterialTheme.typography.bodySmall, color = if (originalLine.warning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)

            task.lastError?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (unverifiableResult) {
                Text(
                    "这一段是否已在原目标落件尚不确定，而原目标不是当前绑定，无法核实，所以不提供改投。" +
                        "切回原目标的绑定后点「重试」即可核对；也可以清除这条记录（不会删除本地录像）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // D-105：用户主动点击才复制；只复制这一个上传文件名，不自动写剪贴板。
                if (displayFileName(task) != null) {
                    TextButton(onClick = {
                        if (copyFileName(textClipboard, task.fileName)) {
                            android.widget.Toast.makeText(
                                context,
                                copiedToast,
                                android.widget.Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }) { Text(stringResource(R.string.upload_copy_file_name)) }
                }
                // 可逐项重试的状态;认证暂停的「重试」=受限鉴权探测,不直接上传。
                // 上传中/已完成不提供重试
                if (task.state in listOf(
                        UploadTaskEntity.STATE_FAILED,
                        UploadTaskEntity.STATE_RETRY_WAIT,
                        UploadTaskEntity.STATE_QUEUED,
                        UploadTaskEntity.STATE_UNRESOLVED,
                        UploadTaskEntity.STATE_AUTH_SUSPECT,
                    )
                ) {
                    TextButton(onClick = onRetry) { Text("重试") }
                }
                if (needsRetarget) {
                    TextButton(onClick = {
                        frozenOld = saved
                        frozenNew = currentTarget
                        confirmRetarget = true
                    }) { Text("确认改投") }
                }
                TextButton(onClick = { confirmRemove = true }) { Text("清除记录") }
            }
        }
    }

    val newTarget = frozenNew
    if (confirmRetarget && newTarget != null) {
        // 只用弹窗冻结的旧/新目标；展示含 base（同 label 不同站可区分）
        AlertDialog(
            onDismissRequest = { confirmRetarget = false },
            title = { Text("确认改投上传目标?") },
            text = {
                // 结果不明的任务只有原目标仍是当前绑定时才会走到这里(见 unverifiableResult):
                // 服务层会先在原目标核实,查不到结论就不改投
                val explainLandedCheck = waitKindOf(task) == UploadWaitKind.RESULT_UNKNOWN
                Text(
                    buildString {
                        append("原目标：")
                        append(targetText(frozenOld))
                        append("\n新目标：")
                        append(targetText(newTarget))
                        if (explainLandedCheck) {
                            append("\n\n这一段是否已在原目标落件尚不确定。确认后会先在原目标核实：已落件则标记为已上传、不再上传；确认未落件才改投。查不到结论时不会改投。")
                        } else {
                            append("\n\n仅该项会重新入队；其他任务保持不变。")
                        }
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmRetarget = false
                    onRetarget(frozenOld, newTarget)
                }) { Text("确认改投") }
            },
            dismissButton = {
                TextButton(onClick = { confirmRetarget = false }) { Text("取消") }
            },
        )
    }

    if (confirmRemove) {
        // 防误删确认:只清上传记录(数据库行),绝不删除本地录像原件;
        // 未完成任务额外警示——清除后该录像不会再自动上传(取证链可能中断)
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text("清除这条上传记录?") },
            text = {
                Text(
                    buildString {
                        append("仅清除本机的上传记录,不会删除本地录像文件。")
                        if (task.state != UploadTaskEntity.STATE_DONE) {
                            append("该录像尚未上传成功,清除后将不再自动上传。")
                        }
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemove = false
                    onRemove()
                }) { Text("清除记录", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemove = false }) { Text("取消") }
            },
        )
    }
}

/**
 * D-105：文件名显示块。可选中的完整名称（不截断、自动换行），并带 contentDescription；
 * 任务没有记录文件名时如实写「文件名未记录」，不造名称。
 */
@Composable
private fun DisplayFileNameBlock(@StringRes labelRes: Int, fileName: String?) {
    val label = stringResource(labelRes)
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (fileName == null) {
            Text(
                stringResource(R.string.upload_file_name_missing),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            SelectionContainer {
                Text(
                    fileName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    softWrap = true,
                    maxLines = Int.MAX_VALUE,
                    modifier = Modifier.semantics { contentDescription = "$label：$fileName" },
                )
            }
        }
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= GB -> "%.1f GB".format(bytes / GB.toFloat())
    bytes >= MB -> "%.1f MB".format(bytes / MB.toFloat())
    bytes >= KB -> "%.0f KB".format(bytes / KB.toFloat())
    else -> "$bytes B"
}

private const val KB = 1L shl 10
private const val MB = 1L shl 20
private const val GB = 1L shl 30

private fun formatTime(epochMs: Long): String =
    java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(epochMs))

/** 目标展示文案：服务端 label（岗位名+主体）+ base；未知目标明示。 */
private fun targetText(t: UploadTarget?): String {
    if (t == null) return "未知（未验证目标）"
    val name = t.label?.takeIf { it.isNotBlank() } ?: ("目标 " + t.id.take(12) + "…")
    return name + " @ " + t.base
}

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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.highlightrecorder.upload.UploadSettings
import com.highlightrecorder.upload.UploadTarget
import com.highlightrecorder.upload.queueStateSubtitle
import com.highlightrecorder.upload.savedTarget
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
            Text("上传队列", style = MaterialTheme.typography.headlineSmall)
        }
        item {
            Text(
                when {
                    !settings.enabled -> "云端自动上传未启用,可在设置页开启;保存的录像仅留在本机,仍可从片库手动上传。"
                    !settings.serverUrlValid -> "服务器地址未配置或无效(仅允许 https 公网地址)。"
                    settings.token.isBlank() && !pair.paired ->
                        "尚未配置凭据:请在设置页完成设备配对(推荐)或填写开发期令牌。"
                    else -> "保存成功后自动上传到 Sodayo SH Drive(${
                        if (pair.paired) "配对目录" else settings.targetFolder
                    })。"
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
    // 目标未验证/已变化且不在上传中/已完成 → 提供逐项确认改投
    val needsRetarget = task.state != UploadTaskEntity.STATE_DONE &&
        task.state != UploadTaskEntity.STATE_UPLOADING &&
        currentTarget != null &&
        (saved == null || !saved.matches(currentTarget))
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    task.fileName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                // P0-B：状态区分四类（GPT 6961327400）——系统计划重试/认证暂停/
                // 需人工确认/排队。RETRY_WAIT 按 nextRetryAt 是否为空分裂：
                // 非空=系统重试中；空=认证暂停（AUTH_SUSPECT 保留 Token 无系统重试）
                val (label, color) = when {
                    task.state == UploadTaskEntity.STATE_DONE -> "已上传" to MaterialTheme.colorScheme.primary
                    task.state == UploadTaskEntity.STATE_FAILED -> "失败" to MaterialTheme.colorScheme.error
                    task.state == UploadTaskEntity.STATE_UPLOADING -> "上传中" to MaterialTheme.colorScheme.tertiary
                    task.state == UploadTaskEntity.STATE_RETRY_WAIT && task.nextRetryAt != null ->
                        "自动重试中" to MaterialTheme.colorScheme.tertiary
                    task.state == UploadTaskEntity.STATE_RETRY_WAIT ->
                        "认证已暂停" to MaterialTheme.colorScheme.error
                    task.state == UploadTaskEntity.STATE_UNRESOLVED ->
                        "需重试确认" to MaterialTheme.colorScheme.error
                    else -> "排队中" to MaterialTheme.colorScheme.onSurfaceVariant
                }
                Text(label, color = color, style = MaterialTheme.typography.labelLarge)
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
                // P0-B：不再显示具体重试时刻——repo 的 nextRetryAt（1s→64s+jitter）
                // 与 WorkManager 真实指数退避（30s 起）不一致，显示确定时间是误导源；
                // 改为次数进度（queueStateSubtitle）由状态行呈现
                queueStateSubtitle(task.state, task.nextRetryAt, task.retryCount).takeIf { it.isNotEmpty() }?.let {
                    append(" · $it")
                }
                append(" · ${formatTime(task.recordedAt)}")
            }
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

            task.lastError?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (task.state in listOf(
                        UploadTaskEntity.STATE_FAILED,
                        UploadTaskEntity.STATE_RETRY_WAIT,
                        UploadTaskEntity.STATE_QUEUED,
                        UploadTaskEntity.STATE_UNRESOLVED,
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
        // PATCH-APK-03b：只用弹窗冻结的旧/新目标；展示含 base（同 label 不同站可区分）。
        AlertDialog(
            onDismissRequest = { confirmRetarget = false },
            title = { Text("确认改投上传目标?") },
            text = {
                Text(
                    buildString {
                        append("原目标：")
                        append(targetText(frozenOld))
                        append("\n新目标：")
                        append(targetText(newTarget))
                        append("\n\n仅该项会重新入队；其他任务保持不变。")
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

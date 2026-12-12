package com.highlightrecorder.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * D-95 首启知情说明 + 权限引导。
 *
 * 先讲清楚：录整个屏幕、只录设备声音、回录最近 N 秒、轻点悬浮球只存本机、
 * 长按悬浮球/回首页停止、默认不上传。系统录屏授权只在用户明确点开始时请求。
 *
 * 权限按实际行为分层：悬浮窗推荐；通知可选；存储仅 Android 9 及以下；
 * 电池优化只是建议，不能暗示必开。
 */
@Composable
fun OnboardingScreen(
    viewModel: MainViewModel,
    uploadViewModel: UploadViewModel,
    onFinished: () -> Unit,
) {
    val context = LocalContext.current
    val perms by viewModel.permissions.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val upload by uploadViewModel.settings.collectAsState()
    val pair by uploadViewModel.pairState.collectAsState()
    val rewind = settings.rewindSeconds

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { viewModel.refreshPermissions() }
    val storageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { viewModel.refreshPermissions() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BrandHeader("手机端取证 · 本地优先")
        Spacer(Modifier.height(4.dp))
        Text("开始前，知道会录什么", style = MaterialTheme.typography.headlineSmall)
        Text(
            "录制的是整个屏幕，屏幕上的消息和切换到的其他应用也可能被录到。请先收起私人内容。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // D-96：按真实设置说明，不写死默认音源与上传开关
                FactRow("回录长度", "最近 $rewind 秒")
                FactRow("声音", audioSourceName(settings.audioSource))
                FactRow(
                    "保存方式",
                    if (perms.overlay) "轻点悬浮球或首页按钮，片段存到本机" else "点首页按钮，片段存到本机",
                )
                FactRow(
                    "停止方式",
                    if (perms.overlay) "长按悬浮球，或回首页停止" else "回首页停止",
                )
                val policy = uploadPolicyInfo(UploadPolicyInput.of(upload, pair.paired, pair.targetVerified, pair.targetLabel))
                FactRow("上传", policy.headline.text)
            }
        }

        // 麦克风未授权而设置里选了麦克风/混音：如实说明开始后会降级
        plannedAudioLine(settings.audioSource, perms.mic).filter { it.warning }.forEach {
            Text(it.text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }

        Text("下一步由系统询问是否共享屏幕；取消或返回都不会开始采集。", style = MaterialTheme.typography.bodySmall)
        Text("权限按实际用途分开，只有屏幕录制会在开始时由系统确认。", style = MaterialTheme.typography.bodySmall)

        PermissionCard(
            title = "悬浮窗（推荐）",
            why = "在游戏画面上显示保存按钮。不授权也能录制，从首页保存即可。",
            granted = perms.overlay,
            optional = true,
        ) { context.startActivity(PermissionHelper.overlaySettingsIntent(context)) }

        PermissionCard(
            title = "屏幕录制（开始时确认）",
            why = "Android 安全要求：每次开始录制都会弹一次系统确认框。",
            granted = true,
            actionLabel = "知道了",
        ) {}

        PermissionCard(
            title = "通知（可选）",
            why = "显示保存结果和录制状态；不授权不阻止录制。",
            granted = perms.notification,
            optional = true,
        ) { notifLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS) }

        PermissionCard(
            title = "存储（仅 Android 9 及以下）",
            why = "新系统通过系统相册保存，不需要这个权限。",
            granted = perms.storage,
            optional = true,
        ) { storageLauncher.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) }

        PermissionCard(
            title = "电池优化白名单（可选建议）",
            why = "长时间录制更稳；不开启也能录制，不是必需项。",
            granted = perms.battery,
            optional = true,
        ) {
            runCatching { context.startActivity(PermissionHelper.batteryWhitelistIntent(context)) }
                .onFailure { context.startActivity(PermissionHelper.appSettingsIntent(context)) }
        }

        Spacer(Modifier.height(4.dp))

        Button(
            onClick = {
                viewModel.markOnboarded()
                onFinished()
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
        ) { Text("完成设置，进入首页") }

        OutlinedButton(
            onClick = {
                viewModel.markOnboarded()
                onFinished()
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
        ) { Text("暂不录制，先看看") }
    }
}

@Composable
private fun PermissionCard(
    title: String,
    why: String,
    granted: Boolean,
    actionLabel: String = "去授权",
    optional: Boolean = false,
    onAction: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(4.dp))
                Text(why, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (granted) {
                Text(
                    if (optional) "已开启" else "已就绪",
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 8.dp),
                )
            } else {
                OutlinedButton(onClick = onAction, modifier = Modifier.padding(start = 8.dp)) {
                    Text(actionLabel)
                }
            }
        }
    }
}

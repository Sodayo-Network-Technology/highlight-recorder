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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.highlightrecorder.upload.showServerUrlError

/**
 * D-95 设备绑定一级入口。
 *
 * 复用既有配对协议（UploadViewModel.pair -> DevicePairingClient -> Keystore 保存），
 * 不重新设计鉴权。只做绑定，不触发上传；若从片库带着片段进来，绑定完成后
 * 回到片库重新展示目标，由本人再次确认。
 */
@Composable
fun PairingScreen(
    uploadViewModel: UploadViewModel,
    pendingClip: Boolean,
    onBack: () -> Unit,
    onReturnToClip: () -> Unit,
) {
    val upload by uploadViewModel.settings.collectAsState()
    val pair by uploadViewModel.pairState.collectAsState()

    var serverUrlDraft by rememberSaveable { mutableStateOf<String?>(null) }
    var pairCode by rememberSaveable { mutableStateOf("") }
    var deviceName by rememberSaveable { mutableStateOf(android.os.Build.MODEL ?: "") }

    val shownServerUrl = serverUrlDraft ?: upload.serverUrl
    val urlInvalid = showServerUrlError(shownServerUrl)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ 返回") }
            Text("绑定设备", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        }

        if (pair.paired) {
            Text("这台手机已绑定", style = MaterialTheme.typography.headlineSmall)
            Text(
                "绑定只确定接收位置；自动上传仍保持关闭，上传要你在片库里逐段确认。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            TargetFacts(
                base = pair.targetBase,
                deviceName = pair.deviceName,
                position = pair.targetLabel,
                targetId = pair.targetId,
            )
            if (!pair.targetVerified) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "服务端没有返回可信接收位置。为避免误投，本机不会提交上传；请重新配对或联系管理员核对岗位。",
                        modifier = Modifier.padding(14.dp),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            if (pendingClip) {
                Button(
                    onClick = onReturnToClip,
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                ) { Text("返回所选片段核对目标") }
            } else {
                Button(onClick = onBack, modifier = Modifier.fillMaxWidth().height(50.dp)) { Text("完成") }
            }
            TextButton(onClick = { uploadViewModel.unpair() }) { Text("解除本机配对") }
            Text(
                "服务端撤销请到 Drive 网页端「设备管理」操作。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text("连接你的云盘", style = MaterialTheme.typography.headlineSmall)
            Text(
                "用本人的云盘账号打开「设备」，选择 Android 和获准岗位，生成 10 位配对码（5 分钟内有效）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedTextField(
                value = shownServerUrl,
                onValueChange = { v ->
                    serverUrlDraft = v
                    uploadViewModel.updateSettings { it.copy(serverUrl = v) }
                },
                label = { Text("云盘地址") },
                placeholder = { Text("https://drive.example.com") },
                singleLine = true,
                isError = urlInvalid,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                supportingText = {
                    if (urlInvalid) Text("仅允许 https 公网地址，拒绝内网/本机地址")
                },
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = pairCode,
                onValueChange = { v -> pairCode = v.filter { it.isLetterOrDigit() }.take(10) },
                label = { Text("配对码（10 位）") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = deviceName,
                onValueChange = { v -> deviceName = v.take(64) },
                label = { Text("设备名称") },
                supportingText = { Text("必须与云盘网页发起配对时填写的名称一致") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    if (pendingClip) {
                        "已保留 1 个片段。绑定完成后会回到它，先核对接收位置；本次绑定不会自动上传。"
                    } else {
                        "本次只绑定设备，自动上传保持关闭。"
                    },
                    modifier = Modifier.padding(14.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }

            pair.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            Button(
                onClick = { uploadViewModel.pair(pairCode, deviceName) },
                enabled = !pair.busy && pairCode.isNotBlank() && deviceName.isNotBlank() && !urlInvalid,
                modifier = Modifier.fillMaxWidth().height(50.dp),
            ) { Text(if (pair.busy) "配对中…" else if (pendingClip) "绑定并返回所选片段" else "绑定设备") }

            OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth().height(46.dp)) {
                Text("稍后再说")
            }
            Text(
                "配对码与令牌不会显示在日志或截图里；5 分钟内有效。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

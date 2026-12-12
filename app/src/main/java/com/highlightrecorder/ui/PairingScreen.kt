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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.highlightrecorder.upload.auth.PairingCode
import com.highlightrecorder.upload.showServerUrlError

/**
 * 设备绑定一级入口。
 *
 * 复用既有配对协议（UploadViewModel.pair → PairingCoordinator → DevicePairingClient → Keystore），
 * 不重新设计鉴权。只做绑定，不触发上传；若从片库带着片段进来，绑定完成后回到片库，
 * 由本人再次确认。
 *
 * D-96：
 *  - 配对码只放在普通 [remember] 里（不进可恢复状态），提交、成功、离开页面即清除；
 *  - 只接受完整的 10 位十六进制码（与 Drive 签发规则一致）；
 *  - 兑换地址就是输入框此刻显示的内容，由协调器先落盘再读回核对；
 *  - 「这次手选仍等确认」与「之后保存的自动上传策略」分开说明。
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
    // 配对码：短暂内存持有。不是 rememberSaveable，旋转/离开页面即丢，不进 Bundle。
    var pairCode by remember { mutableStateOf("") }
    var deviceName by rememberSaveable { mutableStateOf("") }

    val shownServerUrl = serverUrlDraft ?: upload.serverUrl
    val urlInvalid = showServerUrlError(shownServerUrl)
    val codeComplete = PairingCode.looksComplete(pairCode)
    val canSubmit = codeComplete && deviceName.isNotBlank() && !urlInvalid && !pair.busy

    // 绑定成功后立刻清掉输入框里的码
    LaunchedEffect(pair.paired) { if (pair.paired) pairCode = "" }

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
            bindingUploadNote(
                autoUploadOn = upload.enabled,
                pendingClip = pendingClip,
                targetLabel = pair.targetLabel,
            ).forEach { NoticeText(it) }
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
                    else Text("配对码只会发往这里显示的地址；提交时会先保存并核对。")
                },
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = pairCode,
                onValueChange = { v ->
                    // 只保留十六进制字符，最多 10 位；其余输入直接忽略
                    pairCode = v.filter { it.isDigit() || it.lowercaseChar() in 'a'..'f' }.take(PairingCode.LENGTH)
                },
                label = { Text("配对码（10 位）") },
                singleLine = true,
                // 密码键盘：输入法不再把刚输入的字符回显在候选条上，也不进入输入法学习/历史
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    capitalization = KeyboardCapitalization.None,
                ),
                visualTransformation = PasswordVisualTransformation(),
                supportingText = {
                    Text(
                        if (pairCode.isEmpty()) "数字和字母 a–f，共 10 位"
                        else if (!codeComplete) "还差 ${PairingCode.LENGTH - pairCode.length} 位"
                        else "已输入完整配对码",
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = deviceName,
                onValueChange = { v -> deviceName = v.take(64) },
                label = { Text("设备名称") },
                supportingText = { Text("必须与云盘网页发起配对时填写的名称完全一致，否则会被拒绝") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(14.dp)) {
                    bindingUploadNote(
                        autoUploadOn = upload.enabled,
                        pendingClip = pendingClip,
                        targetLabel = null,
                    ).forEach { NoticeText(it) }
                }
            }

            pair.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            Button(
                onClick = {
                    // 把输入框此刻显示的地址原样交给协调器；码只经参数传递，提交后即清空输入框
                    uploadViewModel.pair(pairCode, deviceName, shownServerUrl)
                    pairCode = ""
                },
                enabled = canSubmit,
                modifier = Modifier.fillMaxWidth().height(50.dp),
            ) { Text(if (pair.busy) "配对中…" else if (pendingClip) "绑定并返回所选片段" else "绑定设备") }

            OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth().height(46.dp)) {
                Text("稍后再说")
            }
            Text(
                "配对码和凭据不会显示在日志或截图里；离开本页后输入的码会被清除。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

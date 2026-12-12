package com.highlightrecorder.ui

import android.media.MediaCodecList
import android.media.MediaFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.highlightrecorder.data.AudioSource
import com.highlightrecorder.data.needsMic
import kotlin.math.roundToInt

/**
 * D-95 设置：常用在前，高级在后。
 * 服务器地址/配对码/开发令牌不再放在设置主流程；绑定统一走 PairingScreen。
 * 开源许可、署名与赞助移动到「关于与许可」页。
 */
@Composable
fun SettingsScreen(
    viewModel: MainViewModel,
    uploadViewModel: UploadViewModel,
    onBack: () -> Unit,
    onGoBinding: () -> Unit,
    onGoAbout: () -> Unit,
) {
    val settings by viewModel.settings.collectAsState()
    val settingsError by viewModel.settingsError.collectAsState()
    val settingsResetNotice by viewModel.settingsResetNotice.collectAsState()
    val upload by uploadViewModel.settings.collectAsState()
    val uploadError by uploadViewModel.settingsError.collectAsState()
    val pair by uploadViewModel.pairState.collectAsState()
    var advanced by rememberSaveable { mutableStateOf(false) }

    val hevcSupported = remember {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any {
                it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
            }
        }
    }
    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> if (granted) viewModel.updateSettings { it.copy(audioSource = AudioSource.MIC) } }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BrandHeader("录制与上传偏好")
        Text("设置", style = MaterialTheme.typography.headlineSmall)

        settingsError?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        settingsResetNotice?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        uploadError?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }

        Section("回录：${settings.rewindSeconds} 秒") {
            Slider(
                value = settings.rewindSeconds.toFloat(),
                onValueChange = { v ->
                    viewModel.updateSettings { it.copy(rewindSeconds = (v / 15).roundToInt() * 15) }
                },
                valueRange = 15f..300f,
            )
            val memMb = settings.videoBitrateBps / 8L * (settings.rewindSeconds + 2) / 1_000_000
            Text(
                "内部缓冲约 ${memMb} MB；实际可保存最近 ${settings.rewindSeconds} 秒。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Section("声音") {
            ChipRow(
                options = listOf(
                    AudioSource.INTERNAL to "设备声音",
                    AudioSource.MIC to "麦克风",
                    AudioSource.INTERNAL_AND_MIC to "设备声音+麦克风",
                    AudioSource.MUTE to "静音",
                ),
                selected = settings.audioSource,
            ) { v ->
                when {
                    v.needsMic() && !viewModel.permissions.value.mic ->
                        micLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
                    else -> viewModel.updateSettings { it.copy(audioSource = v) }
                }
            }
            Text(
                "默认只录设备声音。内录仅 Android 10+ 且目标应用允许时有效。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Section("悬浮球") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("隐藏悬浮球")
                    Text(
                        "隐藏后仍正常录制；从本页恢复，首页仍可保存/停止。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.overlayHidden,
                    onCheckedChange = { on -> viewModel.updateSettings { it.copy(overlayHidden = on) } },
                )
            }
            Text("透明度 %.0f%%".format(settings.overlayAlpha * 100), style = MaterialTheme.typography.bodySmall)
            Slider(
                value = settings.overlayAlpha,
                onValueChange = { v -> viewModel.updateSettings { it.copy(overlayAlpha = v) } },
                valueRange = 0f..1f,
            )
            Text("大小 %.2fx".format(settings.overlayScale), style = MaterialTheme.typography.bodySmall)
            Slider(
                value = settings.overlayScale,
                onValueChange = { v -> viewModel.updateSettings { it.copy(overlayScale = v) } },
                valueRange = 0.75f..1.5f,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("贴边时半隐藏", modifier = Modifier.weight(1f))
                Switch(
                    checked = settings.overlayEdgeHide,
                    onCheckedChange = { on -> viewModel.updateSettings { it.copy(overlayEdgeHide = on) } },
                )
            }
        }

        Section("云盘设备") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(if (pair.paired) "已绑定" else "未绑定", fontWeight = FontWeight.Bold)
                    Text(
                        if (pair.paired && pair.targetVerified) {
                            "${pair.deviceName ?: "已绑定设备"} · ${pair.targetLabel ?: "可信岗位"}"
                        } else if (pair.paired) {
                            "已配对，但服务端未返回可信接收位置"
                        } else {
                            "未绑定也能录制和保存，只是不能上传"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Button(onClick = onGoBinding) { Text(if (pair.paired) "查看" else "去绑定") }
            }
        }

        Section("上传") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("保存后自动上传")
                    Text(
                        "关闭时仍可在片库手动选择上传；手动上传必须逐段确认。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = upload.enabled,
                    onCheckedChange = { on -> uploadViewModel.updateSettings { it.copy(enabled = on) } },
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("仅 Wi-Fi 上传", modifier = Modifier.weight(1f))
                Switch(
                    checked = upload.wifiOnly,
                    onCheckedChange = { on -> uploadViewModel.updateSettings { it.copy(wifiOnly = on) } },
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("上传成功后删除本地原件")
                    Text(
                        "默认保留。开启后上传完成即删除本机文件，需自行确认。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = upload.deleteAfterUpload,
                    onCheckedChange = { on -> uploadViewModel.updateSettings { it.copy(deleteAfterUpload = on) } },
                )
            }
            if (upload.enabled && !pair.paired) {
                Text(
                    "自动上传已开启，但尚未绑定设备；保存的片段会留在本机。",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        OutlinedButton(onClick = { advanced = !advanced }, modifier = Modifier.fillMaxWidth()) {
            Text(if (advanced) "收起高级设置" else "高级设置（帧率/码率/编码器）")
        }
        if (advanced) {
            Section("分辨率") {
                ChipRow(
                    options = listOf(
                        0 to "跟随屏幕", 720 to "720p", 1080 to "1080p", 1440 to "2K", 2160 to "4K",
                    ),
                    selected = settings.resolutionShortEdge,
                ) { v -> viewModel.updateSettings { it.copy(resolutionShortEdge = v) } }
                Text(
                    "游戏场景建议 720p/1080p；设备不支持时自动降到编码器上限。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Section("帧率") {
                ChipRow(
                    options = listOf(30 to "30 fps", 60 to "60 fps", 90 to "90 fps", 120 to "120 fps"),
                    selected = settings.frameRate,
                ) { v -> viewModel.updateSettings { it.copy(frameRate = v) } }
            }
            Section("码率：%.1f Mbps".format(settings.videoBitrateBps / 1_000_000f)) {
                ChipRow(
                    options = listOf(4_000_000 to "低", 8_000_000 to "中", 16_000_000 to "高", -1 to "自定义"),
                    selected = if (settings.videoBitrateBps in listOf(4_000_000, 8_000_000, 16_000_000)) {
                        settings.videoBitrateBps
                    } else -1,
                ) { v ->
                    viewModel.updateSettings {
                        it.copy(videoBitrateBps = if (v > 0) v else 12_000_000)
                    }
                }
                if (settings.videoBitrateBps !in listOf(4_000_000, 8_000_000, 16_000_000)) {
                    Slider(
                        value = settings.videoBitrateBps / 1_000_000f,
                        onValueChange = { v ->
                            viewModel.updateSettings { it.copy(videoBitrateBps = (v * 1_000_000).toInt()) }
                        },
                        valueRange = 1f..60f,
                    )
                }
            }
            Section("编码器") {
                ChipRow(
                    options = buildList {
                        add("video/avc" to "H.264")
                        if (hevcSupported) add("video/hevc" to "H.265 (HEVC)")
                    },
                    selected = settings.videoMime,
                ) { v -> viewModel.updateSettings { it.copy(videoMime = v) } }
            }
            Section("回收站：${settings.trashAutoDeleteDays} 天后彻底删除") {
                Slider(
                    value = settings.trashAutoDeleteDays.toFloat(),
                    onValueChange = { v ->
                        viewModel.updateSettings { it.copy(trashAutoDeleteDays = v.roundToInt().coerceIn(1, 90)) }
                    },
                    valueRange = 1f..90f,
                )
            }
        }

        TextButton(onClick = onGoAbout, modifier = Modifier.fillMaxWidth()) { Text("关于与许可") }
        Spacer(Modifier.height(4.dp))
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("返回") }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, fontWeight = FontWeight.Bold)
            content()
        }
    }
}

@Composable
private fun <T> ChipRow(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.horizontalScroll(rememberScrollState()),
    ) {
        options.forEach { (value, label) ->
            FilterChip(
                selected = value == selected,
                onClick = { onSelect(value) },
                label = { Text(label) },
            )
        }
    }
}

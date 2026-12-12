package com.highlightrecorder.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.highlightrecorder.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** D-95 品牌组件：蓝底 S + SODAYO 取证。 */
@Composable
fun BrandHeader(subtitle: String? = null) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF283EBB)),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(R.mipmap.ic_launcher_foreground),
                contentDescription = null,
                modifier = Modifier.size(28.dp),
            )
        }
        Spacer(Modifier.size(10.dp))
        Column {
            Text("SODAYO 取证", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            subtitle?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** 底部四个一级入口（回录 / 片库 / 上传记录 / 设置）。 */
@Composable
fun SodayoBottomBar(
    current: String,
    onHome: () -> Unit,
    onLibrary: () -> Unit,
    onUploads: () -> Unit,
    onSettings: () -> Unit,
) {
    val items = listOf(
        "home" to ("回录" to onHome),
        "library" to ("片库" to onLibrary),
        "uploads" to ("上传记录" to onUploads),
        "settings" to ("设置" to onSettings),
    )
    Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 3.dp) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
        ) {
            // 四个入口平分宽度：窄屏或系统大字号下标签换行，「设置」不会被挤出屏幕。
            // 宽度足够时每个入口仍按文字宽度显示，外观与 D-95 一致。
            val cell = maxWidth / items.size
            val labelPad = if (cell < 96.dp) 6.dp else 16.dp
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                items.forEach { (key, pair) ->
                    val (label, action) = pair
                    val on = key == current
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        Surface(
                            modifier = Modifier.widthIn(max = cell),
                            color = if (on) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                            shape = RoundedCornerShape(24.dp),
                            onClick = action,
                        ) {
                            Text(
                                label,
                                modifier = Modifier.padding(horizontal = labelPad, vertical = 9.dp),
                                textAlign = TextAlign.Center,
                                color = if (on) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
                                fontSize = 14.sp,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 目标事实行（站点/设备/可信岗位/上传身份），缺账号时如实说明。 */
@Composable
fun TargetFacts(
    base: String?,
    deviceName: String?,
    position: String?,
    targetId: String?,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FactRow("站点", base?.trim()?.ifBlank { null } ?: "未提供")
        FactRow("绑定设备", deviceName?.trim()?.ifBlank { null } ?: "已绑定设备（名称未记录）")
        FactRow(
            "可信接收位置",
            position?.trim()?.ifBlank { null }
                ?: if (!targetId.isNullOrBlank()) "已绑定岗位（名称未提供）" else "未验证",
        )
        FactRow("上传账号", "服务端未提供，按绑定岗位接收")
    }
}

@Composable
fun FactRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(start = 12.dp),
        )
    }
}

fun formatDurationMs(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(total / 60, total % 60)
}

fun formatBytesShort(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val mb = bytes / 1_048_576.0
    return if (mb >= 1) "%.1f MB".format(mb) else "%.0f KB".format(bytes / 1024.0)
}

fun formatRecordedAt(ms: Long): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

/** 说明行（D-96）：warning 用强调色；center=true 时居中（首页状态卡）。 */
@Composable
fun NoticeText(line: NoticeLine, center: Boolean = false) {
    Text(
        line.text,
        style = MaterialTheme.typography.bodySmall,
        color = if (line.warning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = if (center) androidx.compose.ui.text.style.TextAlign.Center else androidx.compose.ui.text.style.TextAlign.Start,
    )
}

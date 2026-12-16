package com.highlightrecorder.ui

import android.content.Intent
import android.net.Uri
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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * D-95 关于与许可：开源署名、GPL-3.0、赞助入口从设置主流程移到这里。
 */
@Composable
fun AboutScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val versionName = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
            .getOrNull() ?: "unknown"
    }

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
            Text("关于与许可", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        }
        BrandHeader("SODAYO 取证 · v$versionName")
        Text(
            "本应用用于把游戏中的高光片段保存在本机，并在你明确确认后上传到已绑定的云盘接收位置。默认仅存本机，自动上传默认关闭。",
            style = MaterialTheme.typography.bodyMedium,
        )
        Card {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("开源与署名", fontWeight = FontWeight.Bold)
                Text(
                    "本应用基于 Highlight Recorder（by owen88ob）修改，按 GPL-3.0 许可分发。源码与许可见项目仓库。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "SODAYO 取证品牌与界面改造由 SODAYO 团队维护；正式定名与图标以管理员确认为准。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Card {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("支持原作者", fontWeight = FontWeight.Bold)
                Text(
                    "如果你愿意支持原作者的持续维护，可访问其赞助页。赞助与取证功能无关。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                listOf(
                    "请杯咖啡" to "https://ifdian.net/order/create?plan_id=46e7342a93ba11f1ab6b5254001e7c00&product_type=0&remark=&affiliate_code=",
                    "吃顿好的" to "https://ifdian.net/order/create?plan_id=78c5003a93ba11f1bb9f52540025c377&product_type=0&remark=&affiliate_code=",
                    "强力发电" to "https://ifdian.net/order/create?plan_id=963e89b093ba11f19e7952540025c377&product_type=0&remark=&affiliate_code=",
                ).forEach { (name, url) ->
                    OutlinedButton(
                        onClick = {
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(name) }
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("返回设置") }
    }
}

package com.highlightrecorder.ui

import android.content.Context
import android.view.View
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.highlightrecorder.data.VideoItem

/**
 * D-95 应用内等比回放：不改原片，不依赖系统 chooser。
 * 竖屏/横屏素材都按视频宽高比居中显示，外部播放器保留为备选。
 */
@Composable
fun PlayerScreen(
    item: VideoItem,
    onBack: () -> Unit,
    onUpload: () -> Unit,
    onExternal: () -> Unit,
) {
    val context = LocalContext.current
    var videoView by remember { mutableStateOf<FitVideoView?>(null) }

    DisposableEffect(item.uri) {
        onDispose {
            runCatching { videoView?.stopPlayback() }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) { Text("‹ 片库") }
            Text(
                item.name,
                modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                maxLines = 1,
                fontWeight = FontWeight.Medium,
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "${formatDurationMs(item.durationMs)} · ${formatBytesShort(item.sizeBytes)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            AndroidView(
                factory = { ctx ->
                    FitVideoView(ctx).apply {
                        setMediaController(MediaController(ctx).also { it.setAnchorView(this) })
                        setVideoURI(item.uri)
                        setOnPreparedListener { mp ->
                            videoW = mp.videoWidth
                            videoH = mp.videoHeight
                            requestLayout()
                            start()
                        }
                        videoView = this
                    }
                },
                update = { view ->
                    if (view.tag != item.uri.toString()) {
                        view.tag = item.uri.toString()
                        view.setVideoURI(item.uri)
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }

        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // D-96：这里不替上传承诺原件去向；去向在下一步确认卡上按真实选择说明
            Text(
                "整段原片 · 上传前会再次确认接收位置和原件去向",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = onUpload, modifier = Modifier.fillMaxWidth()) {
                Text("上传到云盘…")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onBack, modifier = Modifier.weight(1f)) { Text("返回片库") }
                OutlinedButton(onClick = onExternal, modifier = Modifier.weight(1f)) { Text("其他应用打开") }
            }
        }
    }
}

/** 按视频宽高比居中测量的 VideoView（不拉伸、不裁切）。 */
private class FitVideoView(context: Context) : VideoView(context) {
    var videoW = 0
    var videoH = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (videoW > 0 && videoH > 0) {
            val maxW = MeasureSpec.getSize(widthMeasureSpec)
            val maxH = MeasureSpec.getSize(heightMeasureSpec)
            val scale = minOf(maxW.toFloat() / videoW, maxH.toFloat() / videoH)
            val w = (videoW * scale).toInt().coerceAtLeast(1)
            val h = (videoH * scale).toInt().coerceAtLeast(1)
            setMeasuredDimension(w, h)
        } else {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
}

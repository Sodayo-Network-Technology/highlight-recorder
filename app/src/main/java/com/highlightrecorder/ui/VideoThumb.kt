package com.highlightrecorder.ui

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.sqrt

/**
 * D-95 代表帧缩略图。
 *
 * MediaStore.loadThumbnail 在部分设备/素材上会取到全黑首帧（D-94 实测两段成片
 * 缩略图全黑）。这里改用 MediaMetadataRetriever 取多个候选时刻，按亮度+对比度
 * 选一张可辨识的帧；仍然失败时回退系统缩略图。整帧保留比例（ContentScale.Fit），
 * 不做中心裁切，避免把 720×1600 成片上方真正的画面裁掉。
 */
object VideoThumbs {
    suspend fun load(context: Context, uri: Uri, maxSide: Int = 360): Bitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
                val candidates = buildList {
                    add(1_000L)
                    if (durationMs > 2_000) {
                        add(durationMs / 4)
                        add(durationMs / 2)
                        add(durationMs * 3 / 4)
                    }
                }
                var best: Bitmap? = null
                var bestScore = -1.0
                for (t in candidates) {
                    val frame = runCatching {
                        retriever.getFrameAtTime(t * 1_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    }.getOrNull() ?: continue
                    val score = frameScore(frame)
                    if (score > bestScore) {
                        best?.recycle()
                        best = frame
                        bestScore = score
                    } else {
                        frame.recycle()
                    }
                }
                best?.let { scaleDown(it, maxSide) }
            } finally {
                runCatching { retriever.release() }
            }
        }.getOrNull() ?: runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                context.contentResolver.loadThumbnail(uri, Size(maxSide, maxSide), null)
            } else null
        }.getOrNull()
    }

    /** 亮度均值 + 对比度；全黑/纯色帧得分低，优先选有内容的帧。 */
    private fun frameScore(bmp: Bitmap): Double {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return -1.0
        val stepX = (w / 16).coerceAtLeast(1)
        val stepY = (h / 16).coerceAtLeast(1)
        var sum = 0.0
        var sum2 = 0.0
        var n = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val c = bmp.getPixel(x, y)
                val luma = 0.299 * ((c shr 16) and 0xFF) + 0.587 * ((c shr 8) and 0xFF) + 0.114 * (c and 0xFF)
                sum += luma
                sum2 += luma * luma
                n++
                x += stepX
            }
            y += stepY
        }
        if (n == 0) return -1.0
        val mean = sum / n
        val variance = (sum2 / n - mean * mean).coerceAtLeast(0.0)
        return mean + sqrt(variance) * 1.5
    }

    private fun scaleDown(bmp: Bitmap, maxSide: Int): Bitmap {
        val side = maxOf(bmp.width, bmp.height)
        if (side <= maxSide) return bmp
        val ratio = maxSide.toFloat() / side
        val out = Bitmap.createScaledBitmap(
            bmp,
            (bmp.width * ratio).toInt().coerceAtLeast(1),
            (bmp.height * ratio).toInt().coerceAtLeast(1),
            true,
        )
        if (out !== bmp) bmp.recycle()
        return out
    }
}

/** 竖屏片段缩略图（保留原片比例）；失败时显示可理解的占位。 */
@Composable
fun ClipThumb(
    uri: Uri,
    modifier: Modifier = Modifier,
    showPlay: Boolean = true,
) {
    val context = LocalContext.current
    var thumb by remember(uri) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(uri) { thumb = VideoThumbs.load(context, uri) }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF12172F)),
        contentAlignment = Alignment.Center,
    ) {
        if (thumb != null) {
            Image(
                bitmap = thumb!!.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
        } else {
            Text("▶", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (showPlay) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xAA0B132B)),
                contentAlignment = Alignment.Center,
            ) { Text("▶", color = Color.White) }
        }
    }
}

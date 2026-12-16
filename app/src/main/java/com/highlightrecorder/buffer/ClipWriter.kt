package com.highlightrecorder.buffer

import android.content.ContentValues
import android.content.Context
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 把环形缓冲的快照封装为 MP4 写入 Movies/高光回录/。
 * 视频从 IDR 分片边界开始拼接,PTS 重定基为 0,保证可解码不花屏。
 */
object ClipWriter {
    private const val TAG = "ClipWriter"
    const val SUB_DIR = "高光回录"

    /** 保存失败的用户可读异常（服务层直接展示 message；技术细节留在 cause）。 */
    class ClipWriteException(message: String, cause: Throwable? = null) : Exception(message, cause)

    class Result(
        val uri: Uri,
        val durationMs: Long,
        val sizeBytes: Long,
    )

    /**
     * 同步写出(请在 IO 线程调用)。
     * [videoFormat] 为编码器输出格式(含 csd);[audioFormat] 为空则只写视频轨。
     */
    fun write(
        context: Context,
        video: List<VideoSegment>,
        audio: List<EncodedPacket>,
        videoFormat: MediaFormat,
        audioFormat: MediaFormat?,
    ): Result {
        require(video.isNotEmpty()) { "no video segments" }

        val name = "高光_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"

        // R42：先做空间守卫——存储不足时给出可操作中文提示，不让英文系统异常
        // （No space left on device / MediaStore insert failed）直接进通知栏。
        val payloadBytes = video.sumOf { it.sizeBytes.toLong() } + audio.sumOf { it.size.toLong() }
        val available = runCatching {
            android.os.StatFs(Environment.getExternalStorageDirectory().absolutePath).availableBytes
        }.getOrDefault(-1L)
        SaveSpaceGuard.shortfallMessage(SaveSpaceGuard.requiredBytes(payloadBytes), available)
            ?.let { throw ClipWriteException(it) }

        // 先算出真正要写的包，再决定建不建音轨：视频长时间无输出时，音频可能全部落在
        // 视频末帧上界之后（rebaseAudio 返回空）。若仍按未过滤的 audio.isNotEmpty()
        // 建一条零样本音轨，MediaMuxer 收尾会失败、整段成片被删——这里改为纯视频保存。
        val videoPackets = PtsRebaser.rebaseVideo(video)
        require(videoPackets.isNotEmpty()) { "no decodable video packets (no keyframe in buffer)" }
        val audioPackets = selectAudioForMux(audioFormat != null, audio, video)

        // 目标:API 29+ 走 MediaStore(PENDING),26-28 写公共目录
        var legacyFile: File? = null
        var pendingUri: Uri? = null
        val muxer: MediaMuxer

        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$SUB_DIR")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = runCatching {
                    context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                }.getOrElse {
                    throw ClipWriteException("无法创建相册文件（存储空间不足或系统存储异常），请清理空间后重试。", it)
                } ?: throw ClipWriteException("无法创建相册文件（存储空间不足或系统存储异常），请清理空间后重试。")
                pendingUri = uri
                val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "w") }
                    .getOrElse {
                        throw ClipWriteException("无法写入相册文件（存储空间不足或系统存储异常），请清理空间后重试。", it)
                    } ?: throw ClipWriteException("无法写入相册文件（存储空间不足或系统存储异常），请清理空间后重试。")
                muxer = runCatching {
                    MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                }.getOrElse {
                    throw ClipWriteException("无法初始化 MP4 封装器（系统编码组件异常），请重启 App 后重试。", it)
                }
                pfd.close()
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                    SUB_DIR,
                ).apply { mkdirs() }
                val file = File(dir, name)
                legacyFile = file
                muxer = runCatching {
                    MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                }.getOrElse {
                    throw ClipWriteException("无法创建视频文件（存储空间不足或目录不可写），请清理空间后重试。", it)
                }
            }
        } catch (t: ClipWriteException) {
            runCatching {
                pendingUri?.let { context.contentResolver.delete(it, null, null) }
                legacyFile?.delete()
            }
            throw t
        }

        var ok = false
        try {
            val videoTrack = muxer.addTrack(videoFormat)
            val audioTrack = if (audioPackets.isNotEmpty()) {
                muxer.addTrack(requireNotNull(audioFormat))
            } else {
                -1
            }
            muxer.start()

            val info = android.media.MediaCodec.BufferInfo()
            for (p in videoPackets) {
                info.set(0, p.size, p.ptsUs, if (p.isKeyFrame) android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(videoTrack, java.nio.ByteBuffer.wrap(p.data), info)
            }
            if (audioTrack >= 0) {
                for (p in audioPackets) {
                    info.set(0, p.size, p.ptsUs, 0)
                    muxer.writeSampleData(audioTrack, java.nio.ByteBuffer.wrap(p.data), info)
                }
                // 诊断:音画不同步排查用(音频尾 - 视频尾 应接近 0)
                com.highlightrecorder.data.FileLogger.log(
                    TAG,
                    "tracks: video ${videoPackets.size}pkts end=${videoPackets.last().ptsUs / 1000}ms, " +
                        "audio ${audioPackets.size}pkts start=${audioPackets.first().ptsUs / 1000}ms " +
                        "end=${audioPackets.last().ptsUs / 1000}ms",
                )
            }
            muxer.stop()
            ok = true

            val last = videoPackets.last()
            val durationMs = last.ptsUs / 1000

            if (pendingUri != null && Build.VERSION.SDK_INT >= 29) {
                val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                context.contentResolver.update(pendingUri, done, null, null)
                val size = legacyFile?.length() ?: querySize(context, pendingUri)
                Log.i(TAG, "clip saved: $pendingUri ${durationMs}ms")
                return Result(pendingUri, durationMs, size)
            }
            val file = legacyFile!!
            val uri = Uri.fromFile(file)
            Log.i(TAG, "clip saved: $file ${durationMs}ms")
            return Result(uri, durationMs, file.length())
        } catch (t: ClipWriteException) {
            throw t
        } catch (t: Throwable) {
            // 写入阶段（MediaMuxer/MediaStore）异常统一转可读文案；ENOSPC 识别
            // 后提示清理空间，其余保留类型+明细供支持排障。
            throw ClipWriteException(SaveSpaceGuard.writeFailureMessage(t), t)
        } finally {
            try {
                muxer.release()
            } catch (_: Throwable) {
            }
            if (!ok) {
                // 失败清理半成品
                try {
                    pendingUri?.let { context.contentResolver.delete(it, null, null) }
                    legacyFile?.delete()
                } catch (t: Throwable) {
                    Log.w(TAG, "cleanup failed", t)
                }
            }
        }
    }

    /**
     * 保存前选择要写入的音轨包：没有音频格式/没有音频包，或全部音频都落在视频上界
     * 之后（视频长时间无输出、音频缓冲比视频更旧）时返回空——调用方据此不建音轨，
     * 按纯视频保存。避免建一条零样本音轨导致 MediaMuxer 收尾失败、整段成片被删。
     * 纯函数，供单元测试锁定（不依赖 Android 运行时）。
     */
    internal fun selectAudioForMux(
        hasAudioFormat: Boolean,
        audio: List<EncodedPacket>,
        video: List<VideoSegment>,
    ): List<EncodedPacket> {
        if (!hasAudioFormat || audio.isEmpty() || video.isEmpty()) return emptyList()
        return PtsRebaser.rebaseAudio(audio, video)
    }

    private fun querySize(context: Context, uri: Uri): Long {
        return try {
            context.contentResolver.query(
                uri, arrayOf(MediaStore.Video.Media.SIZE), null, null, null,
            )?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L } ?: 0L
        } catch (_: Throwable) {
            0L
        }
    }
}

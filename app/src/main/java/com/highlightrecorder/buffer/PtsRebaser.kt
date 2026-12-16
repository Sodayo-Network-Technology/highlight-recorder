package com.highlightrecorder.buffer

/**
 * 保存剪辑时的 PTS 重定基:以首个关键帧为 0,
 * 视频帧平移;音频帧先按视频起点截断再平移,保证音画对齐且时间戳从 0 单调递增。
 */
object PtsRebaser {

    /** 末帧显示时长的下限(约 30fps 一帧),避免单帧视频把上界压成 0。 */
    private const val MIN_TAIL_US = 33_333L

    /** 末帧显示时长上限:异常长间隔(画面长期静止)不能把音轨拖出容器。 */
    private const val MAX_TAIL_US = 2_000_000L

    fun rebaseVideo(segments: List<VideoSegment>): List<EncodedPacket> {
        if (segments.isEmpty()) return emptyList()
        val all = segments.flatMap { it.packets }.sortedBy { it.ptsUs }
        // 安全网:强制切段的分片可能不以关键帧开头,丢弃首个 IDR 之前的包,保证可解码
        val firstKey = all.indexOfFirst { it.isKeyFrame }
        if (firstKey < 0) return emptyList()
        val usable = all.subList(firstKey, all.size)
        val base = usable.first().ptsUs
        return usable.map { EncodedPacket(it.data, it.ptsUs - base, it.isKeyFrame) }
    }

    fun rebaseAudio(audio: List<EncodedPacket>, videoSegments: List<VideoSegment>): List<EncodedPacket> {
        if (videoSegments.isEmpty()) return emptyList()
        // 与 rebaseVideo 同一基准:首个关键帧的 PTS
        val all = videoSegments.flatMap { it.packets }.sortedBy { it.ptsUs }
        val firstKey = all.indexOfFirst { it.isKeyFrame }
        if (firstKey < 0) return emptyList()
        val usable = all.subList(firstKey, all.size)
        val base = usable.first().ptsUs

        // 上界必须与容器里视频轨的实际结束时间一致:MediaMuxer 用「末帧与前一帧的
        // 间隔」补齐最后一帧的显示时长,音轨越过该点会把容器 duration 拉长(现场
        // clip_3:video 23.42s / audio 32.02s → 容器 47.06s)。
        val lastPts = usable.last().ptsUs
        val lastDelta = if (usable.size >= 2) lastPts - usable[usable.size - 2].ptsUs else 0L
        val tailUs = lastDelta.coerceIn(MIN_TAIL_US, MAX_TAIL_US)
        val upperUs = lastPts - base + tailUs

        return audio.filter { it.ptsUs >= base && it.ptsUs - base <= upperUs }
            .sortedBy { it.ptsUs }
            .map { EncodedPacket(it.data, it.ptsUs - base, false) }
    }
}

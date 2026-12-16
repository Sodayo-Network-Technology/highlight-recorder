package com.highlightrecorder.capture

/**
 * 看门狗恢复的纯决策逻辑(可单测,无 Android 依赖)。
 *
 * 背景(I-12):画面静止时 VirtualDisplay 不再送新帧 → 编码器无输出 → 看门狗误判
 * "画面中断"并重启编码器;重启路径此前无条件清空回录缓冲,静止前的画面全部丢失。
 * 新策略:看门狗重启保留缓冲,仅在以下两种不兼容风险出现时才清空:
 *  1) 新编码器输出的 csd-0/csd-1 与重启前不一致(旧缓冲在新参数下不可解码);
 *  2) 重启后首个新包 PTS 明显回跳(两段 PTS 时基不同,拼接会产生乱序流)。
 * 旋转重启(尺寸变更)依旧无条件清空。
 */
object WatchdogPolicy {

    /** 重启后首个新包 PTS 允许的最大回跳量(微秒)。 */
    const val PTS_REWIND_TOLERANCE_US = 100_000L

    /**
     * 判定「恢复成功」所需的持续输出包数。画面静止时每次重启 setSurface 只会
     * 补推 1 帧定格画面——不能据此把恢复失败计数清零(否则退避永远停在 10s,
     * 对静止画面反复重启);只有持续输出(≥该包数)才算真正恢复。
     */
    const val SUSTAINED_PACKETS_AFTER_RESTART = 5

    /** 重启后累计 [packets] 个输出包,是否足以判定编码器输出已持续恢复。 */
    fun outputSustained(packetsSinceRestart: Int): Boolean =
        packetsSinceRestart >= SUSTAINED_PACKETS_AFTER_RESTART

    /** 保存提示的画面空档下限:低于该时长可能只是短暂抖动,不打扰用户。 */
    const val STALE_VIDEO_NOTICE_THRESHOLD_MS = 2_000L

    /**
     * 连续恢复失败后的重试退避间隔:
     * 0 次失败=10s, 1 次=20s, 2 次=40s, ≥3 次=60s 封顶。
     * 画面静止不是故障,长时间无输出属正常,退避可避免对静止画面反复重启;
     * 恢复输出后计数清零,回到 10s 节奏。
     */
    fun backoffDelayMs(failedRecoveries: Int): Long {
        val n = failedRecoveries.coerceIn(0, 3)
        return minOf(10_000L shl n, 60_000L)
    }

    /**
     * 重启前后 csd 是否兼容。双方都为 null 视为兼容(部分编码器 csd 随流内发,
     * 不出现在 format 中——此时无法比较,保守保留缓冲);
     * 单侧缺失或内容不同视为不兼容,调用方应清空缓冲。
     */
    fun csdCompatible(
        prevCsd0: ByteArray?,
        prevCsd1: ByteArray?,
        newCsd0: ByteArray?,
        newCsd1: ByteArray?,
    ): Boolean {
        if (prevCsd0 == null && prevCsd1 == null && newCsd0 == null && newCsd1 == null) {
            return true
        }
        if (prevCsd0 == null != (newCsd0 == null)) return false
        if (prevCsd1 == null != (newCsd1 == null)) return false
        if (prevCsd0 != null && !prevCsd0.contentEquals(newCsd0)) return false
        if (prevCsd1 != null && !prevCsd1.contentEquals(newCsd1)) return false
        return true
    }

    /**
     * 重启后首个新包 PTS 是否出现不可接受的回跳。
     * [lastBufferedPtsUs] 为缓冲最后已知 PTS(无内容时传 [Long.MIN_VALUE])。
     */
    fun ptsRewound(lastBufferedPtsUs: Long, newPacketPtsUs: Long): Boolean {
        if (lastBufferedPtsUs == Long.MIN_VALUE) return false
        return newPacketPtsUs < lastBufferedPtsUs - PTS_REWIND_TOLERANCE_US
    }

    /**
     * 保存成功但画面已停滞时的补充提示。
     *
     * 背景(I-12):画面持续无输出时缓冲里只剩故障前的旧画面,快照按缓冲末包
     * 取 30s 窗口,保存仍会"成功",但成片内容截止在故障发生时刻。仅凭
     * [idleMs] 无法区分「静止画面」和「真故障」,必须同时满足看门狗重启后
     * 一个输出包都没有(真故障)才提示,避免静止保存误报。
     *
     * @param idleMs 距离最后一个真正进入缓冲的视频包的毫秒数,null=尚未录制/无包
     * @param restartProducedNoOutput 重启后至今没有任何视频包(真故障信号)
     */
    fun staleVideoNotice(idleMs: Long?, restartProducedNoOutput: Boolean): String? {
        if (!restartProducedNoOutput) return null
        if (idleMs == null) return null
        if (idleMs < STALE_VIDEO_NOTICE_THRESHOLD_MS) return null
        // 四舍五入到整秒,与通知/Toast 里的「约 N 秒前」一致
        val seconds = ((idleMs + 500) / 1000).toInt()
        return "画面截止到约 $seconds 秒前，最近画面未录到，录制可能已中断"
    }
}

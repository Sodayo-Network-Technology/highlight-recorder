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
}

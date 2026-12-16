package com.highlightrecorder.capture

/**
 * 看门狗恢复的「重启后输出」计数状态（纯 Kotlin，无 Android 依赖，便于单测）。
 *
 * 调用顺序必须是：先 [begin]，再重启编码器；重启过程中新编码器到达的包用
 * [onPacket] 计数。若先重启再把计数清零，静止画面那唯一一帧补推会被覆盖，
 * 进而误判「重启无输出」并在保存时误报画面截止。
 */
internal class RecoveryGate {

    @Volatile
    var awaiting: Boolean = false
        private set

    @Volatile
    var packets: Int = 0
        private set

    fun begin() {
        awaiting = true
        packets = 0
    }

    /** @return true 表示达到「持续输出」阈值，本次恢复计为成功。 */
    fun onPacket(): Boolean {
        if (!awaiting) return false
        packets++
        if (WatchdogPolicy.outputSustained(packets)) {
            awaiting = false
            return true
        }
        return false
    }

    fun reset() {
        awaiting = false
        packets = 0
    }
}

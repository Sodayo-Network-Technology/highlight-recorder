package com.highlightrecorder.capture

import com.highlightrecorder.BuildConfig

/**
 * TEST-ONLY fault injection（只在 debug 变体编译；rc/release 由同名 no-op 实现替代，
 * 发布产物里不含任何实际注入能力）。
 *
 * 用途：验证看门狗对「编码器真故障」的恢复能力。画面静止不产生新帧，而真故障是
 * 输入帧持续到达但输出丢失——两者从输出侧不可区分，只能靠注入模拟后者。
 *
 * 开关（adb shell setprop，500ms 内被 RecordingService 的看门狗 tick 轮询）：
 *  - debug.hltest.drop_output = 1         → 丢弃编码器输出（持续，模拟永久卡死）
 *  - debug.hltest.drop_until_restart = 1  → 丢弃输出直到下一次编码器重启
 *    （模拟「重启能治好」的卡死：重启后输出恢复）
 *  - debug.hltest.save_delay_ms = N       → 保存写盘前先等 N 毫秒（0..20000）
 *    D-99：让「保存进行中长按停止」在真实设备/模拟器上稳定落在写盘窗口内；
 *    rc/release 变体没有这个能力（同名占位恒返回 0）。
 *
 * drop_until_restart 是「一次性」：重启后即使属性仍为 1 也不再重新武装，必须先把
 * 属性清 0 再置 1（新的上升沿）才会再次注入——否则恢复后 400ms 又被丢弃，永远
 * 恢复不了，测不出「重启治愈」的场景。
 */
object FaultInjection {

    private const val PROP_DROP_OUTPUT = "debug.hltest.drop_output"
    private const val PROP_DROP_UNTIL_RESTART = "debug.hltest.drop_until_restart"
    private const val PROP_SAVE_DELAY = "debug.hltest.save_delay_ms"

    @Volatile
    var dropEncoderOutput: Boolean = false
        private set

    @Volatile
    var dropUntilRestart: Boolean = false
        private set

    /** D-99：保存写盘前的测试延迟（毫秒）；仅 debug 变体读得到。 */
    @Volatile
    var saveDelayMs: Long = 0L
        private set

    /** 测试注入点：默认读 Android SystemProperties；单测可替换为内存表。 */
    internal var propertyReader: (String) -> String? = ::readSystemProp

    /** 已被一次「重启」消费的上升沿；属性回到 0 时复位，允许下一次注入。 */
    private var untilRestartEdgeConsumed = false

    @Volatile
    private var lastRefreshMs = 0L

    /** 轮询系统属性刷新注入开关；非 debug 构建直接返回。 */
    fun refresh() {
        if (!BuildConfig.DEBUG) return
        val now = System.currentTimeMillis()
        if (now - lastRefreshMs < 400) return
        lastRefreshMs = now
        dropEncoderOutput = propertyReader(PROP_DROP_OUTPUT) == "1"
        saveDelayMs = propertyReader(PROP_SAVE_DELAY)?.toLongOrNull()?.coerceIn(0L, 20_000L) ?: 0L
        val until = propertyReader(PROP_DROP_UNTIL_RESTART) == "1"
        if (!until) {
            // 属性被清掉：允许下一次 0→1 重新注入。
            untilRestartEdgeConsumed = false
            dropUntilRestart = false
        } else if (!untilRestartEdgeConsumed) {
            dropUntilRestart = true
        }
        // until==true 且已消费：保持 false（重启已治愈，不再重新丢弃）。
    }

    /** 编码器输出是否应被丢弃（rc/release 或未注入时恒为 false）。 */
    fun shouldDropVideoOutput(): Boolean = dropEncoderOutput || dropUntilRestart

    /** D-99：保存写盘前的测试延迟；未注入为 0（rc/release 变体恒为 0）。 */
    fun saveWriteDelayMs(): Long = saveDelayMs

    /** 编码器重启即消费 until-restart 注入（模拟故障被重启治愈）。 */
    fun onEncoderRestarted() {
        if (!BuildConfig.DEBUG) return
        dropUntilRestart = false
        untilRestartEdgeConsumed = true
    }

    /** 单测：恢复初始状态并绕过 400ms 节流。 */
    internal fun resetForTest() {
        lastRefreshMs = 0L
        untilRestartEdgeConsumed = false
        dropEncoderOutput = false
        dropUntilRestart = false
        saveDelayMs = 0L
    }

    /** 单测：绕过 400ms 节流刷新一次（保留已消费的上升沿状态）。 */
    internal fun refreshForTest() {
        lastRefreshMs = 0L
        refresh()
    }

    private fun readSystemProp(name: String): String? = try {
        val c = Class.forName("android.os.SystemProperties")
        c.getMethod("get", String::class.java).invoke(null, name) as? String
    } catch (t: Throwable) {
        null
    }
}

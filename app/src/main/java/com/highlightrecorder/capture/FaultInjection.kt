package com.highlightrecorder.capture

import android.os.Build
import com.highlightrecorder.BuildConfig

/**
 * TEST-ONLY fault injection (debug builds ONLY).
 *
 * 用途:验证看门狗对「编码器真故障」的恢复能力。画面静止不产生新帧,而真故障是
 * 输入帧持续到达但输出丢失——两者从输出侧不可区分,只能靠注入模拟后者。
 *
 * 开关(adb shell setprop, 500ms 内被 RecordingService 的看门狗 tick 轮询):
 *  - debug.hltest.drop_output = 1            → 丢弃编码器输出(持续,模拟永久卡死)
 *  - debug.hltest.drop_until_restart = 1     → 丢弃输出直到下一次编码器重启
 *    (模拟「重启能治好」的卡死:重启后输出恢复)
 *
 * 守门:所有入口先检查 BuildConfig.DEBUG,rc/release 构建中恒为 no-op,
 * 注入标志不可能为 true。本类不含任何发布路径逻辑。
 */
object FaultInjection {

    private const val PROP_DROP_OUTPUT = "debug.hltest.drop_output"
    private const val PROP_DROP_UNTIL_RESTART = "debug.hltest.drop_until_restart"

    @Volatile
    var dropEncoderOutput: Boolean = false
        private set

    @Volatile
    var dropUntilRestart: Boolean = false
        private set

    private var lastRefreshMs = 0L

    /** 轮询系统属性刷新注入开关;非 debug 构建直接返回。 */
    fun refresh() {
        if (!BuildConfig.DEBUG) return
        val now = System.currentTimeMillis()
        if (now - lastRefreshMs < 400) return
        lastRefreshMs = now
        dropEncoderOutput = readProp(PROP_DROP_OUTPUT) == "1"
        dropUntilRestart = readProp(PROP_DROP_UNTIL_RESTART) == "1"
    }

    /** 编码器输出是否应被丢弃(rc/release 或未注入时恒为 false)。 */
    fun shouldDropVideoOutput(): Boolean {
        if (!BuildConfig.DEBUG) return false
        return dropEncoderOutput || dropUntilRestart
    }

    /** 编码器重启即清除 until-restart 注入(模拟故障被重启治愈)。 */
    fun onEncoderRestarted() {
        if (!BuildConfig.DEBUG) return
        dropUntilRestart = false
    }

    private fun readProp(name: String): String? = try {
        val c = Class.forName("android.os.SystemProperties")
        c.getMethod("get", String::class.java).invoke(null, name) as? String
    } catch (t: Throwable) {
        null
    }
}

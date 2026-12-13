package com.highlightrecorder.overlay

import com.highlightrecorder.service.RecordingSession.Phase

/**
 * 悬浮球手势的统一判定（纯逻辑，JVM 可测）。
 * [OverlayManager] 只负责把手势和系统回调翻译成这里的输入，再执行返回的动作。
 *
 * D-99：保存进行中仍是录制会话——长按＝停止（先关采集，正在写的片段照常写完），
 * 单击＝请稍候；不能再说「未在录制」，也不能把用户拉回 App 破坏游戏前台。
 * 已经发过停止请求后、悬浮球真正消失前收到的手势一律吞掉，避免重复停止或误保存。
 */
internal object FloatingBallPolicy {

    /** 单击。 */
    enum class Tap { SAVE, WAIT_SAVING, SWALLOWED, NOT_RECORDING }

    /** 长按。 */
    enum class LongPress { STOP, SWALLOWED, OPEN_APP }

    /**
     * @param stopIssued 本次悬浮球显示期间已经发出过停止请求
     * @param phase       录制服务的会话阶段
     */
    fun tap(stopIssued: Boolean, phase: Phase): Tap = when {
        stopIssued -> Tap.SWALLOWED
        phase == Phase.RECORDING -> Tap.SAVE
        phase == Phase.SAVING -> Tap.WAIT_SAVING
        else -> Tap.NOT_RECORDING
    }

    fun longPress(stopIssued: Boolean, phase: Phase): LongPress = when {
        stopIssued -> LongPress.SWALLOWED
        phase == Phase.RECORDING || phase == Phase.SAVING -> LongPress.STOP
        else -> LongPress.OPEN_APP
    }
}

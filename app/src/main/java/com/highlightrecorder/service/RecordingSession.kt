package com.highlightrecorder.service

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 一次录制会话里「采集 / 保存 / 停止」的编排。
 *
 * 纯 Kotlin，不依赖 Android：[RecordingService] 把真实动作作为 [Host] 注入，
 * 单元测试用可控的假写入器复现「保存进行中长按停止」这类交错。
 * 本类的字段只在 [scope] 的调度线程上读写，[Host] 回调也在该线程执行；只有 [Host.write] 在 [io] 上执行。
 *
 * D-99 的核心约定：停止请求先关采集，再等已经开始的写盘写完。
 * 保存进行中长按一次＝采集当场停止（[Phase.STOPPED_SAVING]），快照已经取出，
 * 写盘照常完成并报告结果，之后才结束会话；重复停止只认第一次。
 */
internal class RecordingSession<S : Any, R>(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val host: Host<S, R>,
) {

    /** 会话阶段：空闲 / 采集中 / 保存中 / 采集已停但保存还在写。 */
    enum class Phase { IDLE, RECORDING, SAVING, STOPPED_SAVING }

    interface Host<S, R> {
        /** 取当前可保存内容的快照；null＝暂时没有可保存的画面（不提示）。 */
        fun takeSnapshot(): S?

        /** 把快照写成可播放的文件（在 IO 线程执行；失败抛异常）。 */
        suspend fun write(snapshot: S): R

        /** 停止接收新画面和声音并释放采集资源。 */
        fun stopCapture()

        fun onStateChanged(phase: Phase)
        suspend fun onSaved(result: R)
        suspend fun onSaveFailed(error: Throwable)

        /** 采集已停、保存仍在进行（界面与通知据此如实说明）。 */
        fun onStoppedWhileSaving()

        /** 本次会话结束（服务可退出）。 */
        fun onSessionEnded()
    }

    var phase: Phase = Phase.IDLE
        private set

    /** 已经请宿主结束过本次会话（避免重复 stopSelf / 重复重置状态）。 */
    private var ended = false

    /** 开始一次新的采集。已有会话（含还在写盘的旧会话）时拒绝，避免两路采集互相踩。 */
    fun captureStarted(): Boolean {
        if (phase != Phase.IDLE) return false
        phase = Phase.RECORDING
        ended = false
        host.onStateChanged(phase)
        return true
    }

    /** 保存最近一段；同一时间只进行一个保存。返回是否已开始保存。 */
    fun requestSave(): Boolean {
        if (phase != Phase.RECORDING) return false
        val snapshot = host.takeSnapshot() ?: return false
        phase = Phase.SAVING
        host.onStateChanged(phase)
        // 写盘一旦开始就必须写完：服务销毁（scope 取消）只影响新采集，不能把已取出的快照写坏。
        scope.launch(NonCancellable) {
            try {
                host.onSaved(withContext(io) { host.write(snapshot) })
            } catch (t: Throwable) {
                host.onSaveFailed(t)
            } finally {
                when (phase) {
                    Phase.STOPPED_SAVING -> {
                        // 停止请求在写盘期间到达：采集早已关闭，写盘完成后才结束会话
                        phase = Phase.IDLE
                        ended = true
                        host.onStateChanged(phase)
                        host.onSessionEnded()
                    }
                    Phase.SAVING -> {
                        phase = Phase.RECORDING
                        host.onStateChanged(phase)
                    }
                    else -> Unit
                }
            }
        }
        return true
    }

    /**
     * 停止录制：先立即释放采集资源。
     * 返回是否处理了本次请求（重复停止、已经结束的会话返回 false）。
     * 保存进行中到达的停止请求：采集当场停止，写盘继续，写完再结束会话。
     */
    fun requestStop(): Boolean = when (phase) {
        Phase.IDLE -> {
            // 还没开始采集的会话：只请宿主收尾（服务空转时收到停止也照常退出）
            if (!ended) {
                ended = true
                host.onSessionEnded()
            }
            false
        }
        Phase.RECORDING -> {
            host.stopCapture()
            phase = Phase.IDLE
            ended = true
            host.onStateChanged(phase)
            host.onSessionEnded()
            true
        }
        Phase.SAVING -> {
            host.stopCapture()
            phase = Phase.STOPPED_SAVING
            host.onStateChanged(phase)
            host.onStoppedWhileSaving()
            true
        }
        Phase.STOPPED_SAVING -> false
    }
}

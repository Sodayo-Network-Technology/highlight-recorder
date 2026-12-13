package com.highlightrecorder.service

import com.highlightrecorder.service.RecordingSession.Phase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D-99：在游戏里点保存后马上长按一次，采集必须当场停止，正在写的那段照常写完。
 * 这里用「可控的慢写入」把顺序钉死：写盘停在快照取得之后、写完之前，先触发停止，
 * 确认采集已断，再放行写盘。延迟与故障只存在于这个测试的假写入器里。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RecordingSessionTest {

    /** 假采集源：测试往里放样本；采集关闭后测试仍然可以往里放（模拟画面还在变）。 */
    private class Source {
        val samples = ArrayList<Int>()
        var open = true
        var stopCalls = 0
    }

    private class FakeHost(val source: Source) : RecordingSession.Host<List<Int>, String> {
        val events = ArrayList<String>()
        val written = ArrayList<List<Int>>()
        val states = ArrayList<Phase>()

        /** 慢写入闸门：放行前一直停在写盘里。 */
        var gate: CompletableDeferred<Unit>? = null
        var failure: Throwable? = null
        var snapshotAvailable = true

        var saved = 0
        var failed = 0
        var ended = 0
        var stoppedWhileSaving = 0

        override fun takeSnapshot(): List<Int>? {
            events += "snapshot"
            return if (snapshotAvailable) source.samples.toList() else null
        }

        override suspend fun write(snapshot: List<Int>): String {
            events += "write-start"
            written += snapshot
            gate?.await()
            failure?.let {
                events += "write-failed"
                throw it
            }
            events += "write-end"
            return "clip(${snapshot.size})"
        }

        override fun stopCapture() {
            events += "capture-closed"
            source.open = false
            source.stopCalls++
        }

        override fun onStateChanged(phase: Phase) {
            states += phase
        }

        override suspend fun onSaved(result: String) {
            saved += 1
            events += "saved"
        }

        override suspend fun onSaveFailed(error: Throwable) {
            failed += 1
            events += "save-failed"
        }

        override fun onStoppedWhileSaving() {
            stoppedWhileSaving += 1
            events += "stopped-while-saving"
        }

        override fun onSessionEnded() {
            ended += 1
            events += "session-ended"
        }

        fun order(vararg marks: String): List<String> = events.filter { it in marks }
    }

    private class Rig(scope: CoroutineScope, dispatcher: kotlinx.coroutines.CoroutineDispatcher) {
        val source = Source()
        val host = FakeHost(source)
        val session = RecordingSession(scope, dispatcher, host)
    }

    private fun TestScope.rig(): Rig {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return Rig(CoroutineScope(SupervisorJob() + dispatcher), dispatcher)
    }

    private fun TestScope.recordingWithSlowSave(): Rig {
        val rig = rig()
        rig.source.samples += listOf(1, 2, 3)
        assertTrue(rig.session.captureStarted())
        rig.host.gate = CompletableDeferred()
        assertTrue(rig.session.requestSave())
        runCurrent()                                  // 写盘已开始，停在闸门上
        assertEquals(listOf(listOf(1, 2, 3)), rig.host.written)
        assertEquals(Phase.SAVING, rig.session.phase)
        return rig
    }

    // ---- 核心动作：点保存，马上长按一次 ----

    @Test
    fun `stop during a save closes capture at once and lets the write finish`() = runTest {
        val rig = recordingWithSlowSave()

        assertTrue(rig.session.requestStop())
        // 停止请求当场生效：采集已关，会话还没结束（写盘未完成）
        assertEquals(1, rig.source.stopCalls)
        assertFalse(rig.source.open)
        assertEquals(Phase.STOPPED_SAVING, rig.session.phase)
        assertEquals(0, rig.host.ended)
        assertEquals(1, rig.host.stoppedWhileSaving)

        // 采集关闭后画面还在变，这些样本不会进入刚才那段
        rig.source.samples += 900
        rig.host.gate!!.complete(Unit)                // 放行写盘
        advanceUntilIdle()

        assertEquals(listOf(listOf(1, 2, 3)), rig.host.written)
        assertEquals(1, rig.host.saved)
        assertEquals(0, rig.host.failed)
        assertEquals(1, rig.host.ended)
        assertEquals(Phase.IDLE, rig.session.phase)
        assertEquals(1, rig.source.stopCalls)
    }

    @Test
    fun `capture is closed before the write is released and the session ends last`() = runTest {
        val rig = recordingWithSlowSave()
        rig.session.requestStop()
        assertEquals(
            listOf("snapshot", "write-start", "capture-closed", "stopped-while-saving"),
            rig.host.order("snapshot", "write-start", "capture-closed", "stopped-while-saving", "write-end", "saved", "session-ended"),
        )
        rig.host.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(
            listOf("snapshot", "write-start", "capture-closed", "stopped-while-saving", "write-end", "saved", "session-ended"),
            rig.host.order("snapshot", "write-start", "capture-closed", "stopped-while-saving", "write-end", "saved", "session-ended"),
        )
    }

    @Test
    fun `a stop during a save never announces recording again`() = runTest {
        val rig = recordingWithSlowSave()
        rig.session.requestStop()
        rig.host.gate!!.complete(Unit)
        advanceUntilIdle()
        val stoppedAt = rig.host.states.indexOf(Phase.STOPPED_SAVING)
        assertTrue(stoppedAt > 0)
        assertFalse(rig.host.states.subList(stoppedAt, rig.host.states.size).contains(Phase.RECORDING))
        assertFalse(rig.host.states.subList(stoppedAt, rig.host.states.size).contains(Phase.SAVING))
    }

    // ---- 保存中的其它输入 ----

    @Test
    fun `a second save during a save is rejected`() = runTest {
        val rig = recordingWithSlowSave()
        assertFalse(rig.session.requestSave())
        assertEquals(1, rig.host.events.count { it == "snapshot" })
        rig.host.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, rig.host.written.size)
        assertEquals(1, rig.host.saved)
    }

    @Test
    fun `save is rejected after a stop`() = runTest {
        val rig = recordingWithSlowSave()
        rig.session.requestStop()
        assertFalse(rig.session.requestSave())
        rig.host.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, rig.host.written.size)
    }

    @Test
    fun `repeated stop requests are idempotent`() = runTest {
        val rig = recordingWithSlowSave()
        assertTrue(rig.session.requestStop())
        assertFalse(rig.session.requestStop())
        assertFalse(rig.session.requestStop())
        assertEquals(1, rig.source.stopCalls)
        assertEquals(1, rig.host.stoppedWhileSaving)
        rig.host.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, rig.host.ended)
        assertFalse(rig.session.requestStop())
        assertEquals(1, rig.source.stopCalls)
        assertEquals(1, rig.host.ended)
    }

    @Test
    fun `a new capture cannot start while the stopped save is still being written`() = runTest {
        val rig = recordingWithSlowSave()
        rig.session.requestStop()
        assertFalse(rig.session.captureStarted())
        assertEquals(Phase.STOPPED_SAVING, rig.session.phase)
        rig.host.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, rig.host.ended)
        // 写完之后可以重新开始
        assertTrue(rig.session.captureStarted())
        assertEquals(Phase.RECORDING, rig.session.phase)
    }

    // ---- 对照：正常录制时停止、正常保存后继续录制 ----

    @Test
    fun `stop while recording with no save in flight ends the session at once`() = runTest {
        val rig = rig()
        rig.session.captureStarted()
        assertTrue(rig.session.requestStop())
        assertEquals(1, rig.source.stopCalls)
        assertEquals(1, rig.host.ended)
        assertEquals(0, rig.host.stoppedWhileSaving)
        assertEquals(Phase.IDLE, rig.session.phase)
    }

    @Test
    fun `a normal save keeps recording afterwards`() = runTest {
        val rig = rig()
        rig.session.captureStarted()
        assertTrue(rig.session.requestSave())
        assertEquals(Phase.SAVING, rig.session.phase)
        advanceUntilIdle()
        assertEquals(Phase.RECORDING, rig.session.phase)
        assertEquals(1, rig.host.saved)
        assertEquals(0, rig.host.ended)
        assertEquals(0, rig.source.stopCalls)
    }

    @Test
    fun `save without anything to save leaves the session recording`() = runTest {
        val rig = rig()
        rig.session.captureStarted()
        rig.host.snapshotAvailable = false
        assertFalse(rig.session.requestSave())
        assertEquals(Phase.RECORDING, rig.session.phase)
        assertEquals(0, rig.host.written.size)
    }

    // ---- 写入失败 ----

    @Test
    fun `write failure after a stop is reported and ends the session once`() = runTest {
        val rig = recordingWithSlowSave()
        rig.session.requestStop()
        rig.host.failure = IllegalStateException("no space left on device")
        rig.host.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(0, rig.host.saved)
        assertEquals(1, rig.host.failed)
        assertEquals(1, rig.host.ended)
        assertEquals(Phase.IDLE, rig.session.phase)
    }

    @Test
    fun `write failure while still recording keeps recording`() = runTest {
        val rig = recordingWithSlowSave()
        rig.host.failure = IllegalStateException("no space left on device")
        rig.host.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(0, rig.host.saved)
        assertEquals(1, rig.host.failed)
        assertEquals(0, rig.host.ended)
        assertEquals(Phase.RECORDING, rig.session.phase)
    }

    // ---- 退出与取消 ----

    @Test
    fun `cancelling the owner during the write still reports the result and ends the session`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val owner = CoroutineScope(SupervisorJob() + dispatcher)
        val rig = Rig(owner, dispatcher)
        rig.source.samples += listOf(1, 2, 3)
        rig.session.captureStarted()
        rig.host.gate = CompletableDeferred()
        rig.session.requestSave()
        runCurrent()
        rig.session.requestStop()
        owner.cancel()                                 // 服务被销毁：scope 取消
        rig.host.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, rig.host.saved)
        assertEquals(0, rig.host.failed)
        assertEquals(1, rig.host.ended)
    }

    @Test
    fun `stop on an idle session only asks the owner to end`() = runTest {
        val rig = rig()
        assertFalse(rig.session.requestStop())
        assertEquals(1, rig.host.ended)
        assertEquals(Phase.IDLE, rig.session.phase)
    }
}

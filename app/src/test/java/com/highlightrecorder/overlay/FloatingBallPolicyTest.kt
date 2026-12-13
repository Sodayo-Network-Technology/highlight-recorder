package com.highlightrecorder.overlay

import com.highlightrecorder.overlay.FloatingBallPolicy.LongPress
import com.highlightrecorder.overlay.FloatingBallPolicy.Tap
import com.highlightrecorder.service.RecordingSession.Phase
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * D-99：悬浮球手势的判定。
 * 保存进行中仍然是录制状态：长按只发停止，单击只提示稍候，都不能说成「未在录制」。
 */
class FloatingBallPolicyTest {

    @Test
    fun `long-press during a save stops the recording`() {
        assertEquals(LongPress.STOP, FloatingBallPolicy.longPress(stopIssued = false, phase = Phase.SAVING))
    }

    @Test
    fun `long-press while recording stops the recording`() {
        assertEquals(LongPress.STOP, FloatingBallPolicy.longPress(stopIssued = false, phase = Phase.RECORDING))
    }

    @Test
    fun `tap during a save asks to wait and does not save again`() {
        assertEquals(Tap.WAIT_SAVING, FloatingBallPolicy.tap(stopIssued = false, phase = Phase.SAVING))
    }

    @Test
    fun `tap while recording saves`() {
        assertEquals(Tap.SAVE, FloatingBallPolicy.tap(stopIssued = false, phase = Phase.RECORDING))
    }

    @Test
    fun `after a stop was issued the following tap and long-press are swallowed`() {
        for (phase in Phase.values()) {
            assertEquals("tap at $phase", Tap.SWALLOWED, FloatingBallPolicy.tap(stopIssued = true, phase = phase))
            assertEquals("long-press at $phase", LongPress.SWALLOWED, FloatingBallPolicy.longPress(stopIssued = true, phase = phase))
        }
    }

    @Test
    fun `not recording means tap says so and long-press opens the app`() {
        assertEquals(Tap.NOT_RECORDING, FloatingBallPolicy.tap(stopIssued = false, phase = Phase.IDLE))
        assertEquals(LongPress.OPEN_APP, FloatingBallPolicy.longPress(stopIssued = false, phase = Phase.IDLE))
        assertEquals(Tap.NOT_RECORDING, FloatingBallPolicy.tap(stopIssued = false, phase = Phase.STOPPED_SAVING))
        assertEquals(LongPress.OPEN_APP, FloatingBallPolicy.longPress(stopIssued = false, phase = Phase.STOPPED_SAVING))
    }
}

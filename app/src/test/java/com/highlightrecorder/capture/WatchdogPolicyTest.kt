package com.highlightrecorder.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WatchdogPolicyTest {

    @Test
    fun `正常保存不出提示`() {
        assertNull(WatchdogPolicy.staleVideoNotice(10_000L, restartProducedNoOutput = false))
    }

    @Test
    fun `故障刚开始未触发看门狗不出提示`() {
        assertNull(WatchdogPolicy.staleVideoNotice(1_999L, restartProducedNoOutput = true))
    }

    @Test
    fun `静止画面重启后有补推帧不出提示`() {
        // 静止场景:重启后 packetsSinceRestart>0,restartProducedNoOutput=false
        assertNull(WatchdogPolicy.staleVideoNotice(8_000L, restartProducedNoOutput = false))
    }

    @Test
    fun `短故障恢复后不出提示`() {
        assertNull(WatchdogPolicy.staleVideoNotice(30_000L, restartProducedNoOutput = false))
    }

    @Test
    fun `尚无视频包时不出提示`() {
        assertNull(WatchdogPolicy.staleVideoNotice(null, restartProducedNoOutput = true))
    }

    @Test
    fun `持续无输出25秒出现提示`() {
        assertEquals(
            "画面截止到约 25 秒前，最近画面未录到，录制可能已中断",
            WatchdogPolicy.staleVideoNotice(25_000L, restartProducedNoOutput = true),
        )
    }

    @Test
    fun `持续无输出50秒出现提示`() {
        assertEquals(
            "画面截止到约 50 秒前，最近画面未录到，录制可能已中断",
            WatchdogPolicy.staleVideoNotice(50_000L, restartProducedNoOutput = true),
        )
    }

    @Test
    fun `提示秒数四舍五入`() {
        assertEquals(
            "画面截止到约 25 秒前，最近画面未录到，录制可能已中断",
            WatchdogPolicy.staleVideoNotice(24_500L, restartProducedNoOutput = true),
        )
        assertEquals(
            "画面截止到约 24 秒前，最近画面未录到，录制可能已中断",
            WatchdogPolicy.staleVideoNotice(24_499L, restartProducedNoOutput = true),
        )
        assertEquals(
            "画面截止到约 2 秒前，最近画面未录到，录制可能已中断",
            WatchdogPolicy.staleVideoNotice(2_000L, restartProducedNoOutput = true),
        )
    }
}

package com.highlightrecorder.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 看门狗恢复计数：必须在重启编码器之前 begin()；重启过程中到达的包要算作
 * 「本次恢复的输出」，否则静止画面补推的那一帧会被清零覆盖，保存时误报画面截止。
 */
class RecoveryGateTest {

    @Test
    fun beginThenPacketCounts_andFifthPacketCompletesRecovery() {
        val gate = RecoveryGate()
        gate.begin()
        assertTrue(gate.awaiting)
        for (i in 1..4) {
            assertFalse("前 4 包未达持续输出阈值", gate.onPacket())
            assertEquals(i, gate.packets)
            assertTrue(gate.awaiting)
        }
        assertTrue("第 5 包达成持续输出", gate.onPacket())
        assertFalse(gate.awaiting)
    }

    @Test
    fun packetBeforeBeginIsNotCounted() {
        // 旧顺序（先重启后 begin）下回调先到：包不被计入，随后 begin 清零。
        val gate = RecoveryGate()
        assertFalse(gate.onPacket())
        assertEquals(0, gate.packets)
        gate.begin()
        assertEquals("begin 后计数从 0 开始", 0, gate.packets)
    }

    @Test
    fun resetClearsAwaitingAndCount() {
        val gate = RecoveryGate()
        gate.begin()
        gate.onPacket()
        gate.reset()
        assertFalse(gate.awaiting)
        assertEquals(0, gate.packets)
    }
}

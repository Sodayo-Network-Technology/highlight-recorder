package com.highlightrecorder.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PcmMixerTest {

    private fun bufOf(vararg shorts: Int): ByteBuffer {
        val b = ByteBuffer.allocate(shorts.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        shorts.forEach { b.putShort(it.toShort()) }
        return b
    }

    private fun shorts(b: ByteBuffer, count: Int): List<Int> =
        (0 until count).map { b.getShort(it * 2).toInt() }

    @Test
    fun `立体声混音相加且不改变原始字节序`() {
        val dst = bufOf(100, -200, 3000, -4000)
        val src = bufOf(50, -50, 1000, 1000)
        val n = PcmMixer.mixStereoInto(dst, src, 8, 8)
        assertEquals(8, n)
        assertEquals(listOf(150, -250, 4000, -3000), shorts(dst, 4))
    }

    @Test
    fun `混音截幅不溢出`() {
        val dst = bufOf(30000, -30000)
        val src = bufOf(10000, -10000)
        PcmMixer.mixStereoInto(dst, src, 4, 4)
        assertEquals(listOf(32767, -32768), shorts(dst, 2))
    }

    @Test
    fun `单声道混入立体声两声道同加`() {
        val dst = bufOf(1000, 2000, -1000, -2000) // 2 帧立体声
        val src = bufOf(500, -500) // 2 帧单声道
        PcmMixer.mixMonoIntoStereo(dst, src, 4, 8)
        assertEquals(listOf(1500, 2500, -1500, -2500), shorts(dst, 4))
    }

    @Test
    fun `单声道扩展立体声`() {
        val src = bufOf(123, -456, 789)
        val dst = ByteBuffer.allocate(16)
        val bytes = PcmMixer.monoToStereo(dst, src, 6)
        assertEquals(12, bytes)
        assertEquals(listOf(123, 123, -456, -456, 789, 789), shorts(dst, 6))
    }

    @Test
    fun `源短于目标时只混有效部分`() {
        val dst = bufOf(1, 2, 3, 4)
        val src = bufOf(10, 20)
        val n = PcmMixer.mixStereoInto(dst, src, 4, 8)
        assertEquals(4, n)
        assertEquals(listOf(11, 22, 3, 4), shorts(dst, 4))
    }

    // ---- I-12:看门狗保留缓冲恢复的决策逻辑回归 ----

    @Test
    fun `看门狗退避间隔按连续失败次数翻倍且封顶60秒`() {
        assertEquals(10_000L, WatchdogPolicy.backoffDelayMs(0))
        assertEquals(20_000L, WatchdogPolicy.backoffDelayMs(1))
        assertEquals(40_000L, WatchdogPolicy.backoffDelayMs(2))
        assertEquals(60_000L, WatchdogPolicy.backoffDelayMs(3))
        assertEquals(60_000L, WatchdogPolicy.backoffDelayMs(7))
        assertEquals(10_000L, WatchdogPolicy.backoffDelayMs(-1))
    }

    @Test
    fun `看门狗csd一致时判定兼容不清缓冲`() {
        val p0 = byteArrayOf(1, 2, 3)
        val p1 = byteArrayOf(4, 5)
        val n0 = byteArrayOf(1, 2, 3)
        val n1 = byteArrayOf(4, 5)
        assertTrue(WatchdogPolicy.csdCompatible(p0, p1, n0, n1))
        assertTrue(WatchdogPolicy.csdCompatible(null, null, null, null))
    }

    @Test
    fun `看门狗csd变化或单侧缺失时判定不兼容清缓冲`() {
        val p0 = byteArrayOf(1, 2, 3)
        val p1 = byteArrayOf(4, 5)
        val n0 = byteArrayOf(1, 2, 9)
        val n1 = byteArrayOf(4, 5)
        assertFalse("csd-0 内容不同", WatchdogPolicy.csdCompatible(p0, p1, n0, n1))
        assertFalse("新编码器缺 csd-1", WatchdogPolicy.csdCompatible(p0, p1, n0, null))
        assertFalse("重启前无 format 记录,新编码器有 csd", WatchdogPolicy.csdCompatible(null, null, n0, n1))
    }

    @Test
    fun `看门狗PTS守卫仅拦截明显回跳`() {
        // 缓冲无历史(重启前没内容):不拦截
        assertFalse(WatchdogPolicy.ptsRewound(Long.MIN_VALUE, 0L))
        // 正常单调推进:不拦截
        assertFalse(WatchdogPolicy.ptsRewound(1_000_000L, 1_033_334L))
        // 100ms 容差内的小幅回跳:不清缓冲
        assertFalse(WatchdogPolicy.ptsRewound(1_000_000L, 950_000L))
        // 大幅回跳(新编码器时基重置到 0):拦截,清缓冲
        assertTrue(WatchdogPolicy.ptsRewound(1_000_000L, 0L))
    }

    @Test
    fun `看门狗恢复判定需要持续输出_静止重启单帧不算恢复`() {
        // 静止画面重启后 setSurface 只补推 1 帧定格:不足以判定恢复
        assertFalse(WatchdogPolicy.outputSustained(1))
        assertFalse(WatchdogPolicy.outputSustained(WatchdogPolicy.SUSTAINED_PACKETS_AFTER_RESTART - 1))
        // 达到阈值:持续输出,恢复成功,失败计数清零
        assertTrue(WatchdogPolicy.outputSustained(WatchdogPolicy.SUSTAINED_PACKETS_AFTER_RESTART))
        assertTrue(WatchdogPolicy.outputSustained(300))
    }
}

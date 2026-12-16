package com.highlightrecorder.capture

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * debug 专用：drop_until_restart 必须一次性消费——重启后即使系统属性仍为 1，
 * 也不得重新武装；只有属性先回 0 再置 1（新的上升沿）才再次注入。
 */
class FaultInjectionTest {

    private val props = HashMap<String, String>()

    @After
    fun tearDown() {
        FaultInjection.propertyReader = { null }
        FaultInjection.resetForTest()
    }

    private fun setUp() {
        FaultInjection.propertyReader = { props[it] }
        FaultInjection.resetForTest()
    }

    @Test
    fun untilRestartIsConsumedByEncoderRestart() {
        setUp()
        props["debug.hltest.drop_until_restart"] = "1"
        FaultInjection.refreshForTest()
        assertTrue("首次注入应生效", FaultInjection.dropUntilRestart)
        assertTrue(FaultInjection.shouldDropVideoOutput())

        FaultInjection.onEncoderRestarted()
        assertFalse("重启后应立即恢复输出", FaultInjection.dropUntilRestart)

        // 属性仍为 1（未清理）：继续轮询不得重新武装。
        FaultInjection.refreshForTest()
        assertFalse("属性未清时不得重新注入", FaultInjection.dropUntilRestart)
        assertFalse(FaultInjection.shouldDropVideoOutput())

        // 清 0 再置 1 = 新的上升沿，允许再次注入。
        props["debug.hltest.drop_until_restart"] = "0"
        FaultInjection.refreshForTest()
        props["debug.hltest.drop_until_restart"] = "1"
        FaultInjection.refreshForTest()
        assertTrue("新的上升沿应重新注入", FaultInjection.dropUntilRestart)
    }

    @Test
    fun persistentDropOutputUnaffectedByRestart() {
        setUp()
        props["debug.hltest.drop_output"] = "1"
        FaultInjection.refreshForTest()
        assertTrue(FaultInjection.dropEncoderOutput)
        FaultInjection.onEncoderRestarted()
        assertTrue("持续丢弃不因重启结束", FaultInjection.shouldDropVideoOutput())
    }
}

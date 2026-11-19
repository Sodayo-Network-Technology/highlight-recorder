package com.highlightrecorder.buffer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SaveSpaceGuardTest {

    @Test
    fun `requiredBytes adds headroom and clamps negatives`() {
        assertEquals(SaveSpaceGuard.HEADROOM_BYTES, SaveSpaceGuard.requiredBytes(0))
        assertEquals(100 + SaveSpaceGuard.HEADROOM_BYTES, SaveSpaceGuard.requiredBytes(100))
        assertEquals(SaveSpaceGuard.HEADROOM_BYTES, SaveSpaceGuard.requiredBytes(-5))
    }

    @Test
    fun `shortfallMessage null when unknown or enough`() {
        assertNull(SaveSpaceGuard.shortfallMessage(1000, -1))
        assertNull(SaveSpaceGuard.shortfallMessage(1000, 1000))
        assertNull(SaveSpaceGuard.shortfallMessage(1000, 5000))
    }

    @Test
    fun `shortfallMessage actionable when insufficient`() {
        val msg = SaveSpaceGuard.shortfallMessage(64L * 1024 * 1024, 8L * 1024 * 1024)
        assertTrue(msg != null)
        assertTrue(msg!!.contains("存储空间不足"))
        assertTrue(msg.contains("MB"))
        assertTrue(msg.contains("清理空间后重试"))
    }

    @Test
    fun `writeFailureMessage detects ENOSPC in cause chain`() {
        val t = IOException("write failed", IOException("No space left on device"))
        val msg = SaveSpaceGuard.writeFailureMessage(t)
        assertTrue(msg.contains("存储空间不足"))
        assertTrue(msg.contains("清理空间后重试"))
    }

    @Test
    fun `writeFailureMessage keeps type and detail for other failures`() {
        val msg = SaveSpaceGuard.writeFailureMessage(IllegalStateException("muxer broken"))
        assertTrue(msg.contains("保存失败"))
        assertTrue(msg.contains("IllegalStateException"))
        assertTrue(msg.contains("muxer broken"))
    }
}

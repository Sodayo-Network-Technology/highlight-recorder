package com.highlightrecorder.buffer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回归：视频长时间无输出时，音频可能全部落在视频末帧上界之后；此时不得再建零样本
 * 音轨（否则 MediaMuxer 收尾失败、整段成片被删），应按纯视频保存。
 */
class ClipWriterAudioSelectionTest {

    private fun video(lastPtsUs: Long): List<VideoSegment> {
        val seg = VideoSegment(0)
        seg.append(EncodedPacket(byteArrayOf(1), 0, isKeyFrame = true))
        seg.append(EncodedPacket(byteArrayOf(2), lastPtsUs, isKeyFrame = false))
        return listOf(seg)
    }

    private fun audio(vararg pts: Long): List<EncodedPacket> =
        pts.map { EncodedPacket(byteArrayOf(3), it, isKeyFrame = false) }

    @Test
    fun audioEntirelyAfterVideoEnd_isDroppedByRebase() {
        // 视频 0..1s（末帧间隔 1s → 上界 2s），音频最早 5s：重定基后为空。
        assertTrue(PtsRebaser.rebaseAudio(audio(5_000_000), video(1_000_000)).isEmpty())
    }

    @Test
    fun selectAudio_returnsEmpty_whenAllAudioAfterUpperBound() {
        // 根因场景：有音频格式与音频包，但全部被裁掉 → 不建音轨、纯视频保存。
        assertTrue(ClipWriter.selectAudioForMux(true, audio(5_000_000), video(1_000_000)).isEmpty())
    }

    @Test
    fun selectAudio_keepsAlignedAudio() {
        val selected = ClipWriter.selectAudioForMux(true, audio(1_500_000), video(1_000_000))
        assertEquals(1, selected.size)
        assertEquals(1_500_000L, selected[0].ptsUs)
    }

    @Test
    fun selectAudio_returnsEmpty_whenNoAudioFormatOrNoPackets() {
        assertTrue(ClipWriter.selectAudioForMux(false, audio(500_000), video(1_000_000)).isEmpty())
        assertTrue(ClipWriter.selectAudioForMux(true, emptyList(), video(1_000_000)).isEmpty())
        assertTrue(ClipWriter.selectAudioForMux(true, audio(500_000), emptyList()).isEmpty())
    }
}

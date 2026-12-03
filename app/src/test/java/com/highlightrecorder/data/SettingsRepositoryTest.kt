package com.highlightrecorder.data

import androidx.datastore.core.CorruptionException
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.highlightrecorder.testing.FakeDataStore
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Dft-I12-03 回归测试:录制设置 DataStore I/O 失败不得令调用方崩溃
 * (与 Dft-I12-01 同一崩溃类别)。
 *
 * 测试替身 [FakeDataStore](com.highlightrecorder.testing)不依赖 Android 设备/真实文件系统。
 */
class SettingsRepositoryTest {

    @Test
    fun updateWriteFailure_doesNotEscape() = runBlocking {
        val fake = FakeDataStore(
            initial = legacyPrefs(),
            writeFailure = FileNotFoundException(WRITE_FAILURE_MESSAGE),
        )
        val repo = SettingsRepository(fake)
        val before = repo.settings.first()

        val outcome = runCatching { repo.update { it.copy(rewindSeconds = 60) } }

        assertTrue(
            "update() 在 DataStore 写入失败时不得向外抛出,实际抛出: ${outcome.exceptionOrNull()}",
            outcome.isSuccess,
        )
        assertEquals("写入失败不得半应用:录制设置应保持旧值", before, repo.settings.first())
    }

    /**
     * 读取 I/O 失败时 fail-closed 为 [RecordingSettings] 默认值——这是
     * [SettingsHolder] 已使用的安全录制基线(内部音频、720p30、8Mbps、30s 回退)。
     */
    @Test
    fun readIOException_failsClosedToRecordingDefaults() = runBlocking {
        val fake = FakeDataStore(
            initial = legacyPrefs(),
            readFailure = IOException("disk gone"),
        )
        val repo = SettingsRepository(fake)

        val outcome = runCatching { repo.settings.first() }

        assertTrue(
            "settings 读取失败时不得向外抛出,实际抛出: ${outcome.exceptionOrNull()}",
            outcome.isSuccess,
        )
        assertEquals(
            "读取失败必须 fail-closed 为安全录制默认值",
            RecordingSettings(),
            outcome.getOrThrow(),
        )
    }

    @Test
    fun readCorruption_failsClosedInsteadOfEscaping() = runBlocking {
        val fake = FakeDataStore(
            initial = legacyPrefs(),
            readFailure = CorruptionException("corrupt preferences", null),
        )
        val repo = SettingsRepository(fake)

        val outcome = runCatching { repo.settings.first() }

        assertTrue(
            "settings 在 DataStore 文件损坏时不得向外抛出,实际抛出: ${outcome.exceptionOrNull()}",
            outcome.isSuccess,
        )
        assertEquals("损坏时 fail-closed 为安全录制默认值", RecordingSettings(), outcome.getOrThrow())
    }

    @Test
    fun updateSuccess_persistsTransform() = runBlocking {
        val fake = FakeDataStore(initial = legacyPrefs())
        val repo = SettingsRepository(fake)

        val outcome = runCatching { repo.update { it.copy(rewindSeconds = 45, overlayAlpha = 0.5f) } }

        assertTrue("正常写入不得失败: ${outcome.exceptionOrNull()}", outcome.isSuccess)
        val settings = repo.settings.first()
        assertEquals(45, settings.rewindSeconds)
        assertEquals(0.5f, settings.overlayAlpha, 0.0001f)
    }

    @Test
    fun updateWriteFailure_returnsFailureResult_andKeepsPreviousValues() = runBlocking {
        val fake = FakeDataStore(
            initial = legacyPrefs(),
            writeFailure = FileNotFoundException(WRITE_FAILURE_MESSAGE),
        )
        val repo = SettingsRepository(fake)
        val before = repo.settings.first()

        val result = repo.update { it.copy(rewindSeconds = 60) }

        assertTrue("写入失败必须返回 Failure,实际: $result", result is RecordingSettingsUpdateResult.Failure)
        assertTrue(
            "Failure 应携带原始 I/O 异常",
            (result as RecordingSettingsUpdateResult.Failure).cause is FileNotFoundException,
        )
        assertEquals("写入失败不得半应用:录制设置应保持旧值", before, repo.settings.first())
    }

    @Test
    fun readIOException_signalsErrorAndFailsClosed() = runBlocking {
        val io = IOException("disk gone")
        val fake = FakeDataStore(initial = legacyPrefs(), readFailure = io)
        val repo = SettingsRepository(fake)

        assertEquals("读取失败 fail-closed 为安全默认值", RecordingSettings(), repo.settings.first())
        assertSame("读取失败必须通过 readErrors 暴露", io, repo.readErrors.first())
    }

    /**
     * 语义选择:文件损坏同样 fail-closed 为默认值,但**必须**通过 readErrors
     * 暴露为错误信号,不能被静默吞成「用户主动使用默认设置」。
     */
    @Test
    fun corruptionFailure_isSurfacedAsErrorSignal_notSilentlyDefaulted() = runBlocking {
        val corruption = CorruptionException("corrupt preferences", null)
        val fake = FakeDataStore(initial = legacyPrefs(), readFailure = corruption)
        val repo = SettingsRepository(fake)

        assertEquals(RecordingSettings(), repo.settings.first())
        assertSame("损坏必须作为错误信号暴露", corruption, repo.readErrors.first())
    }

    @Test
    fun successfulUpdate_hasNoErrorSignal() = runBlocking {
        val fake = FakeDataStore()
        val repo = SettingsRepository(fake)

        val result = repo.update { it.copy(rewindSeconds = 45) }

        assertTrue("正常写入应成功: $result", result is RecordingSettingsUpdateResult.Success)
        assertEquals(45, repo.settings.first().rewindSeconds)
        assertNull(
            "成功写入不得产生读取错误信号",
            withTimeoutOrNull(200) { repo.readErrors.first() },
        )
    }

    private fun legacyPrefs(): Preferences =
        emptyPreferences().toMutablePreferences().apply {
            this[intPreferencesKey("rewind_seconds")] = 45
            this[intPreferencesKey("resolution_short_edge")] = 1080
            this[intPreferencesKey("frame_rate")] = 60
            this[intPreferencesKey("video_bitrate_bps")] = 12_000_000
            this[stringPreferencesKey("video_mime")] = "video/hevc"
            this[stringPreferencesKey("audio_source")] = AudioSource.MIC.name
            this[floatPreferencesKey("overlay_alpha")] = 0.7f
            this[floatPreferencesKey("overlay_scale")] = 1.5f
            this[booleanPreferencesKey("overlay_edge_hide")] = true
            this[booleanPreferencesKey("overlay_hidden")] = true
            this[intPreferencesKey("trash_auto_delete_days")] = 7
        }.toPreferences()

    private companion object {
        const val WRITE_FAILURE_MESSAGE =
            "settings.preferences_pb.tmp: open failed: EACCES (Permission denied)"
    }
}

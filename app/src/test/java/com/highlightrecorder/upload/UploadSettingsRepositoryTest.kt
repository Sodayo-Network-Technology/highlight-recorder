package com.highlightrecorder.upload

import androidx.datastore.core.CorruptionException
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.highlightrecorder.testing.FakeDataStore
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Dft-I12-01 回归测试:上传设置 DataStore I/O 失败不得令调用方崩溃。
 *
 * 测试替身 [FakeDataStore](com.highlightrecorder.testing)注入 [DataStore],
 * 不依赖 Android 设备/真实文件系统。
 */
class UploadSettingsRepositoryTest {

    @Test
    fun updateWriteFailure_doesNotEscape() = runBlocking {
        val fake = FakeDataStore(
            initial = legacyPrefs(),
            writeFailure = FileNotFoundException(WRITE_FAILURE_MESSAGE),
        )
        val repo = UploadSettingsRepository(fake)
        val before = repo.snapshot()

        val outcome = runCatching {
            repo.update { it.copy(serverUrl = "https://next.example.com", enabled = false) }
        }

        assertTrue(
            "update() 在 DataStore 写入失败时不得向外抛出,实际抛出: ${outcome.exceptionOrNull()}",
            outcome.isSuccess,
        )
        assertEquals("写入失败不得半应用:设置应保持旧值", before, repo.snapshot())
    }

    /**
     * 读取 I/O 失败时 fail-closed:返回默认 [UploadSettings](enabled=false、serverUrl="").
     */
    @Test
    fun readIOException_failsClosedToDefaults() = runBlocking {
        val fake = FakeDataStore(
            initial = legacyPrefs(),
            readFailure = IOException("disk gone"),
        )
        val repo = UploadSettingsRepository(fake)

        val outcome = runCatching { repo.snapshot() }

        assertTrue(
            "snapshot() 在 DataStore 读取失败时不得向外抛出,实际抛出: ${outcome.exceptionOrNull()}",
            outcome.isSuccess,
        )
        val settings = outcome.getOrThrow()
        assertFalse("读取失败必须 fail-closed:enabled=false", settings.enabled)
        assertEquals("读取失败必须 fail-closed:serverUrl 为空", "", settings.serverUrl)
    }

    /**
     * 损坏文件同样不得令读取方崩溃;此处先断言 fail-closed,
     * 「必须暴露可观察错误信号、不被静默吞掉」在 corruptionFailure_isSurfacedAsErrorSignal 验证。
     */
    @Test
    fun readCorruption_failsClosedInsteadOfEscaping() = runBlocking {
        val fake = FakeDataStore(
            initial = legacyPrefs(),
            readFailure = CorruptionException("corrupt preferences", null),
        )
        val repo = UploadSettingsRepository(fake)

        val outcome = runCatching { repo.snapshot() }

        assertTrue(
            "snapshot() 在 DataStore 文件损坏时不得向外抛出,实际抛出: ${outcome.exceptionOrNull()}",
            outcome.isSuccess,
        )
        assertEquals("损坏时 fail-closed 为默认配置", UploadSettings(), outcome.getOrThrow())
    }

    @Test
    fun updateSuccess_persistsTransform() = runBlocking {
        val fake = FakeDataStore()
        val repo = UploadSettingsRepository(fake)

        val outcome = runCatching {
            repo.update {
                it.copy(
                    enabled = true,
                    serverUrl = " https://drive.example.com ",
                    token = " tok ",
                    targetFolder = " /取证 ",
                )
            }
        }

        assertTrue("正常写入不得失败: ${outcome.exceptionOrNull()}", outcome.isSuccess)
        val settings = repo.snapshot()
        assertTrue(settings.enabled)
        assertEquals("https://drive.example.com", settings.serverUrl)
        assertEquals("tok", settings.token)
        assertEquals("/取证", settings.targetFolder)
    }

    @Test
    fun updateWriteFailure_returnsFailureResult_andKeepsPreviousValues() = runBlocking {
        val fake = FakeDataStore(
            initial = legacyPrefs(),
            writeFailure = FileNotFoundException(WRITE_FAILURE_MESSAGE),
        )
        val repo = UploadSettingsRepository(fake)
        val before = repo.snapshot()

        val result = repo.update { it.copy(serverUrl = "https://next.example.com") }

        assertTrue("写入失败必须返回 Failure,实际: $result", result is UploadSettingsUpdateResult.Failure)
        assertTrue(
            "Failure 应携带原始 I/O 异常",
            (result as UploadSettingsUpdateResult.Failure).cause is FileNotFoundException,
        )
        assertEquals("写入失败不得半应用:设置应保持旧值", before, repo.snapshot())
    }

    @Test
    fun readIOException_signalsErrorAndFailsClosed() = runBlocking {
        val io = IOException("disk gone")
        val fake = FakeDataStore(initial = legacyPrefs(), readFailure = io)
        val repo = UploadSettingsRepository(fake)

        assertEquals("读取失败 fail-closed 为默认配置", UploadSettings(), repo.snapshot())
        assertSame("读取失败必须通过 readErrors 暴露", io, repo.readErrors.first())
    }

    /**
     * 语义选择:文件损坏同样 fail-closed 为默认值(不向调用方抛异常),但**必须**
     * 通过 readErrors 暴露为错误信号——不能被静默吞成「用户关闭了上传」。
     */
    @Test
    fun corruptionFailure_isSurfacedAsErrorSignal_notSilentlyDefaulted() = runBlocking {
        val corruption = CorruptionException("corrupt preferences", null)
        val fake = FakeDataStore(initial = legacyPrefs(), readFailure = corruption)
        val repo = UploadSettingsRepository(fake)

        assertEquals(UploadSettings(), repo.snapshot())
        assertSame("损坏必须作为错误信号暴露", corruption, repo.readErrors.first())
    }

    @Test
    fun successfulUpdate_hasNoErrorSignal() = runBlocking {
        val fake = FakeDataStore()
        val repo = UploadSettingsRepository(fake)

        val result = repo.update {
            it.copy(enabled = true, serverUrl = "https://drive.example.com", token = "tok")
        }

        assertTrue("正常写入应成功: $result", result is UploadSettingsUpdateResult.Success)
        assertTrue(repo.snapshot().enabled)
        assertNull(
            "成功写入不得产生读取错误信号",
            withTimeoutOrNull(200) { repo.readErrors.first() },
        )
    }

    /**
     * Codex P2 回归(上传侧同型):瞬时读取失败后订阅不得永久结束,
     * 重订阅成功必须恢复真实持久化值。
     */
    @Test
    fun transientReadFailure_recoversToPersistedValues() = runBlocking {
        val fake = FakeDataStore(initial = legacyPrefs(), failReadsFirst = 2)
        val repo = UploadSettingsRepository(fake)

        val emitted = withTimeoutOrNull(5_000) { repo.settings.take(3).toList() }

        assertNotNull("读取恢复后流必须继续发出真实值,不得在 catch 后永久结束", emitted)
        assertEquals(
            "失败后必须继续订阅并恢复:期望 [默认, 默认, 真实值]",
            3,
            emitted!!.size,
        )
        assertEquals("第 1 次失败后 fail-closed", UploadSettings(), emitted[0])
        assertEquals("第 2 次失败后仍 fail-closed", UploadSettings(), emitted[1])
        assertTrue("重订阅成功后恢复 enabled", emitted[2].enabled)
        assertEquals(
            "重订阅成功后恢复 serverUrl",
            "https://legacy.example.com",
            emitted[2].serverUrl,
        )
    }

    /** Codex P1(第 2 轮)回归:上传侧持续读取失败同样不得把异常抛给收集方。 */
    @Test
    fun persistentReadFailure_keepsFailingClosedWithoutThrowing() = runBlocking {
        val fake = FakeDataStore(initial = legacyPrefs(), failReadsFirst = Int.MAX_VALUE)
        val repo = UploadSettingsRepository(fake)

        val emitted = withTimeoutOrNull(10_000) { repo.settings.take(5).toList() }

        assertNotNull("持续失败也不得结束/抛出,必须保持 fail-closed", emitted)
        assertEquals("必须持续发出默认值", 5, emitted!!.size)
        assertTrue("重试期间始终 fail-closed", emitted.all { it == UploadSettings() })
    }

    private fun legacyPrefs(): Preferences =
        emptyPreferences().toMutablePreferences().apply {
            this[booleanPreferencesKey("upload_enabled")] = true
            this[stringPreferencesKey("upload_server_url")] = "https://legacy.example.com"
            this[stringPreferencesKey("upload_token")] = "legacy-token"
            this[booleanPreferencesKey("upload_wifi_only")] = true
            this[booleanPreferencesKey("upload_delete_after")] = false
            this[stringPreferencesKey("upload_target_folder")] = "/手机取证"
        }.toPreferences()

    private companion object {
        const val WRITE_FAILURE_MESSAGE =
            "upload_settings.preferences_pb.tmp: open failed: EACCES (Permission denied)"
    }
}

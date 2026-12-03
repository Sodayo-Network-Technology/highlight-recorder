package com.highlightrecorder.upload

import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import com.highlightrecorder.data.SettingsCorruptionSignal
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * JVM 真路径回归(上传侧同型):临时目录 PreferenceDataStoreFactory.create +
 * 预写坏字节,生产损坏 handler([uploadSettingsCorruptionRecovery],与
 * Context.uploadDataStore 实际装配的同一 lambda)必须被触发并向
 * [SettingsCorruptionSignal] 上报 UPLOAD 信号。
 */
class UploadSettingsCorruptionRealPathTest {

    @Before
    fun setUp() {
        SettingsCorruptionSignal.clear()
    }

    @Test
    fun corruptedFile_productionHandlerReportsSignal_andRecoversEmptyPreferences() {
        SettingsCorruptionSignal.clear()
        val dir = Files.createTempDirectory("hr-upload-settings-corrupt").toFile()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            // 预写坏字节:非合法 protobuf(tag 0 非法),序列化器解析失败 → CorruptionException
            File(dir, DATASTORE_FILE_NAME).writeBytes(GARBAGE_BYTES)

            val store = PreferenceDataStoreFactory.create(
                scope = scope,
                corruptionHandler = ReplaceFileCorruptionHandler(uploadSettingsCorruptionRecovery),
                produceFile = { File(dir, DATASTORE_FILE_NAME) },
            )

            val prefs = runBlocking { store.data.first() }

            assertTrue(
                "损坏重置后应得到空 preferences,实际: ${prefs.asMap().keys}",
                prefs.asMap().isEmpty(),
            )
            assertTrue(
                "生产损坏 handler 必须上报 UPLOAD 重置信号,实际: ${SettingsCorruptionSignal.stores.value}",
                SettingsCorruptionSignal.Store.UPLOAD in SettingsCorruptionSignal.stores.value,
            )
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun healthyFile_doesNotReportSignal() {
        SettingsCorruptionSignal.clear()
        val dir = Files.createTempDirectory("hr-upload-settings-clean").toFile()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val store = PreferenceDataStoreFactory.create(
                scope = scope,
                corruptionHandler = ReplaceFileCorruptionHandler(uploadSettingsCorruptionRecovery),
                produceFile = { File(dir, DATASTORE_FILE_NAME) },
            )

            runBlocking {
                store.edit { it[booleanPreferencesKey("probe")] = true }
                val prefs = store.data.first()
                assertEquals("健康文件应正常读回写入值", true, prefs[booleanPreferencesKey("probe")])
            }

            assertFalse(
                "健康文件不得触发损坏信号,实际: ${SettingsCorruptionSignal.stores.value}",
                SettingsCorruptionSignal.Store.UPLOAD in SettingsCorruptionSignal.stores.value,
            )
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    private companion object {
        const val DATASTORE_FILE_NAME = "upload_settings.preferences_pb"

        /** 非法 protobuf 字节流(tag=0),确保解析必然失败。 */
        val GARBAGE_BYTES = byteArrayOf(0x00, 0x00, 0x00)
    }
}

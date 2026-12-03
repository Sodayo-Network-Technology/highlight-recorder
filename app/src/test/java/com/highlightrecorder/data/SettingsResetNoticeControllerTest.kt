package com.highlightrecorder.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 信号 → 提示文案映射回归(注入 [MutableStateFlow] 作为信号替身):
 * 任一存储损坏重置后,对应提示必须出现且文案精确;另一存储不受影响。
 */
class SettingsResetNoticeControllerTest {

    @Test
    fun emptySignal_showsNoNotice() {
        val fake = MutableStateFlow(emptySet<SettingsCorruptionSignal.Store>())
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        try {
            val controller = SettingsResetNoticeController(fake, scope)

            assertNull("无信号不得出现录制侧提示", controller.recordingNotice.value)
            assertNull("无信号不得出现上传侧提示", controller.uploadNotice.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun recordingSignal_mapsToNoticeText_uploadUnaffected() {
        val fake = MutableStateFlow(emptySet<SettingsCorruptionSignal.Store>())
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        try {
            val controller = SettingsResetNoticeController(fake, scope)

            fake.value = setOf(SettingsCorruptionSignal.Store.RECORDING)

            assertEquals(
                "录制设置损坏重置必须出现精确提示文案",
                SettingsResetNoticeController.NOTICE_TEXT,
                controller.recordingNotice.value,
            )
            assertNull("录制侧信号不得误触发上传侧提示", controller.uploadNotice.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun uploadSignal_mapsToNoticeText_recordingUnaffected() {
        val fake = MutableStateFlow(emptySet<SettingsCorruptionSignal.Store>())
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        try {
            val controller = SettingsResetNoticeController(fake, scope)

            fake.value = setOf(SettingsCorruptionSignal.Store.UPLOAD)

            assertEquals(
                "上传设置损坏重置必须出现精确提示文案",
                SettingsResetNoticeController.NOTICE_TEXT,
                controller.uploadNotice.value,
            )
            assertNull("上传侧信号不得误触发录制侧提示", controller.recordingNotice.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun bothStores_mapToNoticeText_onBothNotices() {
        val fake = MutableStateFlow(emptySet<SettingsCorruptionSignal.Store>())
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        try {
            val controller = SettingsResetNoticeController(fake, scope)

            fake.value = setOf(
                SettingsCorruptionSignal.Store.RECORDING,
                SettingsCorruptionSignal.Store.UPLOAD,
            )

            assertEquals(
                "两个存储同时损坏重置必须各自出现提示",
                SettingsResetNoticeController.NOTICE_TEXT,
                controller.recordingNotice.value,
            )
            assertEquals(
                SettingsResetNoticeController.NOTICE_TEXT,
                controller.uploadNotice.value,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun noticeText_isExactRequiredWording() {
        assertEquals(
            "提示文案必须为需求指定的简体中文措辞",
            "检测到设置文件损坏，已恢复默认值",
            SettingsResetNoticeController.NOTICE_TEXT,
        )
    }
}

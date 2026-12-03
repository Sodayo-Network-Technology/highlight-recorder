package com.highlightrecorder.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * 「设置文件损坏已重置」信号 → 设置页提示文案的映射。
 *
 * 注入 [corruptionStores](JVM 单测用测试替身)后,一旦信号出现,
 * 对应存储的提示文案保持到进程结束(与 DataStore 内存态已回落默认值一致);
 * 两个设置存储各自独立映射,互不影响。
 */
class SettingsResetNoticeController(
    corruptionStores: Flow<Set<SettingsCorruptionSignal.Store>>,
    scope: CoroutineScope,
) {
    private val _recordingNotice = MutableStateFlow<String?>(null)

    /** 录制设置文件被损坏重置时的提示;null=无需提示。 */
    val recordingNotice: StateFlow<String?> = _recordingNotice

    private val _uploadNotice = MutableStateFlow<String?>(null)

    /** 上传设置文件被损坏重置时的提示;null=无需提示。 */
    val uploadNotice: StateFlow<String?> = _uploadNotice

    init {
        scope.launch {
            corruptionStores.collect { stores ->
                if (SettingsCorruptionSignal.Store.RECORDING in stores) {
                    _recordingNotice.value = NOTICE_TEXT
                }
                if (SettingsCorruptionSignal.Store.UPLOAD in stores) {
                    _uploadNotice.value = NOTICE_TEXT
                }
            }
        }
    }

    companion object {
        /** 设置页提示文案(简体中文);两个存储共用。 */
        const val NOTICE_TEXT = "检测到设置文件损坏，已恢复默认值"
    }
}

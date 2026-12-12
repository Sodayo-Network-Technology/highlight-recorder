package com.highlightrecorder.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.highlightrecorder.data.RecordingSettings
import com.highlightrecorder.data.RecordingSettingsUpdateResult
import com.highlightrecorder.data.SettingsCorruptionSignal
import com.highlightrecorder.data.SettingsHolder
import com.highlightrecorder.data.SettingsRepository
import com.highlightrecorder.data.SettingsResetNoticeController
import com.highlightrecorder.service.RecordingService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val settingsRepo = SettingsRepository(app)

    /** 设置项(持久化),同时桥接到 [SettingsHolder] 供服务读取。 */
    val settings: StateFlow<RecordingSettings> = settingsRepo.settings
        .stateIn(viewModelScope, SharingStarted.Eagerly, RecordingSettings())

    /** 录制设置读取/保存错误(UI 错误色提示);null 表示当前无错误。 */
    private val _settingsError = MutableStateFlow<String?>(null)
    val settingsError: StateFlow<String?> = _settingsError

    /**
     * 录制设置 DataStore 文件损坏被重置为默认值的提示(错误色提示行);
     * null=无需提示。信号由 [SettingsCorruptionSignal] 进程级上报,
     * 一旦出现保持到进程结束(与内存态已回落默认值一致)。
     */
    val settingsResetNotice: StateFlow<String?> = SettingsResetNoticeController(
        SettingsCorruptionSignal.stores,
        viewModelScope,
    ).recordingNotice

    init {
        viewModelScope.launch {
            settings.collect { SettingsHolder.current = it }
        }
        viewModelScope.launch {
            // 读取失败会让 settings fail-closed 为默认值;把原因暴露给 UI。
            settingsRepo.readErrors.collect {
                _settingsError.value = SETTINGS_READ_ERROR
            }
        }
    }

    fun updateSettings(transform: (RecordingSettings) -> RecordingSettings) {
        viewModelScope.launch {
            try {
                when (val result = settingsRepo.update(transform)) {
                    is RecordingSettingsUpdateResult.Failure -> {
                        // 写入失败不半应用;错误展示给 UI,下一次成功保存时清除。
                        _settingsError.value = SETTINGS_SAVE_ERROR
                        return@launch
                    }
                    RecordingSettingsUpdateResult.Success -> _settingsError.value = null
                }
                // 录制中时让服务重建悬浮窗(隐藏/透明度/大小实时生效);未录制时服务收到即自停。
                // 仅在保存成功后刷新:失败时不应把落盘失败的设置推给服务。
                val ctx = getApplication<Application>()
                ctx.startService(
                    android.content.Intent(ctx, RecordingService::class.java)
                        .setAction(RecordingService.ACTION_REFRESH_OVERLAY),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 兜底:任何未预期异常都不得逃逸 viewModelScope(否则 → 主线程崩溃)
                _settingsError.value = SETTINGS_SAVE_ERROR
            }
        }
    }

    /** 权限快照,页面 onResume 时 [refreshPermissions]。 */
    data class PermissionSnapshot(
        val overlay: Boolean = false,
        val notification: Boolean = false,
        val storage: Boolean = false,
        val battery: Boolean = false,
        val mic: Boolean = false,
    ) {
        val mandatoryOk: Boolean get() = overlay && notification && storage
    }

    private val _permissions = MutableStateFlow(PermissionSnapshot())
    val permissions: StateFlow<PermissionSnapshot> = _permissions

    val recordingState = RecordingService.state
    val bufferedSeconds = RecordingService.bufferedSeconds
    val recordingStartedAtMs = RecordingService.startedAtMs
    val savedEvents = RecordingService.savedEvents
    /** D-96：现在保存能得到的秒数（按实际缓冲，不按设定值）。 */
    val savableSeconds = RecordingService.savableSeconds
    /** D-96：本次采集的实际音频状态。 */
    val captureAudio = RecordingService.captureAudio
    /** D-96：最近一次保存的真实结果。 */
    val lastSaved = RecordingService.lastSaved

    /** D-96：录制期间悬浮球现在是否画得出来（服务按系统实际判定发布；未录制为 false）。 */
    val overlayUsable = RecordingService.overlayUsable

    /** 首次启动是否已完成引导。 */
    private val prefs = app.getSharedPreferences("app", Application.MODE_PRIVATE)
    private val _onboarded = MutableStateFlow(prefs.getBoolean("onboarded", false))
    val onboarded: StateFlow<Boolean> = _onboarded

    fun refreshPermissions() {
        val ctx = getApplication<Application>()
        _permissions.value = PermissionSnapshot(
            overlay = PermissionHelper.overlayGranted(ctx),
            notification = PermissionHelper.notificationGranted(ctx),
            storage = PermissionHelper.storageGranted(ctx),
            battery = PermissionHelper.batteryWhitelistGranted(ctx),
            mic = PermissionHelper.micGranted(ctx),
        )
    }

    fun markOnboarded() {
        prefs.edit().putBoolean("onboarded", true).apply()
        _onboarded.value = true
    }

    fun requestStop() {
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            ctx.startService(
                android.content.Intent(ctx, RecordingService::class.java)
                    .setAction(RecordingService.ACTION_STOP),
            )
        }
    }

    fun requestSave() {
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            ctx.startService(
                android.content.Intent(ctx, RecordingService::class.java)
                    .setAction(RecordingService.ACTION_SAVE),
            )
        }
    }

    private companion object {
        const val SETTINGS_SAVE_ERROR = "录制设置未能保存：存储不可写，请检查手机存储空间后重试"
        const val SETTINGS_READ_ERROR = "录制设置读取失败，已按默认值运行；请检查手机存储空间后重试"
    }
}

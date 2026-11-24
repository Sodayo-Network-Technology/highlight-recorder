package com.highlightrecorder.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.highlightrecorder.upload.BaseUrlValidator
import com.highlightrecorder.upload.Deps
import com.highlightrecorder.upload.UploadCoordinator
import com.highlightrecorder.upload.UploadScheduler
import com.highlightrecorder.upload.UploadSettings
import com.highlightrecorder.upload.auth.DevicePairingClient
import com.highlightrecorder.upload.db.UploadTaskEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class UploadViewModel(app: Application) : AndroidViewModel(app) {

    private val deps = Deps.get(app)

    val tasks: StateFlow<List<UploadTaskEntity>> = deps.repo.observeTasks()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val settings: StateFlow<UploadSettings> = deps.settingsRepo.settings
        .stateIn(viewModelScope, SharingStarted.Lazily, UploadSettings())

    /** 设备配对状态(交接单 §3:sdkt_ Token 存 Keystore,90 天有效,无在线轮换)。 */
    data class PairUiState(
        val paired: Boolean = false,
        val deviceId: Long = -1L,
        val expiresAtMs: Long = 0L,
        val busy: Boolean = false,
        val error: String? = null,
    )

    private val _pairState = MutableStateFlow(PairUiState())
    val pairState: StateFlow<PairUiState> = _pairState

    init {
        refreshPairState()
    }

    fun refreshPairState() {
        val store = deps.tokenStore
        _pairState.value = PairUiState(
            paired = store.isPaired(),
            deviceId = store.deviceId(),
            expiresAtMs = store.expiresAtMs(),
        )
    }

    /** 用网页端生成的配对码兑换设备 Token;成功即保存(Keystore 加密)。
     *  设备名必须与网页端发起配对时的名称一致(契约 §3.2,不符=403)。 */
    fun pair(pairCode: String, deviceName: String) {
        val code = pairCode.trim()
        val name = deviceName.trim()
        if (code.isEmpty() || name.isEmpty() || _pairState.value.busy) return
        viewModelScope.launch {
            _pairState.value = _pairState.value.copy(busy = true, error = null)
            try {
                val settings = deps.settingsRepo.snapshot()
                val base = BaseUrlValidator.validate(settings.serverUrl)
                    ?: throw com.highlightrecorder.upload.auth.PairingException("请先填写有效的服务器地址(https 公网)")
                val client = DevicePairingClient(base)
                val result = client.exchange(code, name)
                // PATCH-APK-03：token 与「本次已验证的 base + 目标身份」同批落盘
                deps.tokenStore.save(
                    token = result.token,
                    deviceId = result.deviceId,
                    ingestUri = result.ingestUri,
                    expiresAtMs = result.expiresAtMs,
                    pairBase = base.toString(),
                    ingestTargetId = result.ingestTargetId,
                    ingestTargetLabel = result.ingestTargetLabel,
                )
                refreshPairState()
                // 配对成功立即恢复认证暂停/排队任务,不等下次 App 启动的 reconcile
                // (兑现队列文案"重新配对成功后会自动继续上传")
                UploadCoordinator.resumeAfterAuthRestored(getApplication())
                _pairState.value = _pairState.value.copy(busy = false)
            } catch (e: Exception) {
                _pairState.value = _pairState.value.copy(busy = false, error = e.message ?: "配对失败")
            }
        }
    }

    /** 解除本机配对(清除本地 Token;服务端撤销请在 Drive 网页端操作)。 */
    fun unpair() {
        deps.tokenStore.clear()
        refreshPairState()
    }

    fun updateSettings(transform: (UploadSettings) -> UploadSettings) {
        viewModelScope.launch {
            val old = deps.settingsRepo.snapshot()
            deps.settingsRepo.update(transform)
            val next = deps.settingsRepo.snapshot()
            // WorkManager 约束在入队时固定:wifiOnly 变化需对 pending 任务重新入队,
            // 否则已排队任务一直沿用旧约束(如切"仅 Wi-Fi"后仍走流量/反之傻等 Wi-Fi)
            if (old.wifiOnly != next.wifiOnly) {
                UploadCoordinator.onWifiOnlyChanged(getApplication(), next.wifiOnly)
            }
        }
    }

    /** 当前配对的可信目标（未配对/旧配对缺身份 = null）。UI 用于展示改投目标。 */
    fun currentTarget(): com.highlightrecorder.upload.UploadTarget? =
        deps.tokenStore.uploadSnapshot()?.target

    /** 改投提示（单项确认结果；null=无）。 */
    private val _retargetNotice = MutableStateFlow<String?>(null)
    val retargetNotice: StateFlow<String?> = _retargetNotice

    fun clearRetargetNotice() { _retargetNotice.value = null }

    /**
     * PATCH-APK-03：单项确认改投到当前已验证绑定（事务/CAS：上传中/已完成拒绝）。
     * 任务目标变化不再自动续传——必须由用户逐项确认。
     */
    fun retarget(id: String) {
        viewModelScope.launch {
            val binding = deps.tokenStore.uploadSnapshot()
            if (binding == null) {
                _retargetNotice.value = "当前配对无可信目标身份，请先重新配对"
                return@launch
            }
            val ok = deps.repo.retarget(id, binding.target)
            if (ok) {
                UploadScheduler.enqueue(getApplication(), id, deps.settingsRepo.snapshot().wifiOnly)
                _retargetNotice.value = "已按当前目标重新入队"
            } else {
                _retargetNotice.value = "该项正在上传或已完成，未改投（队列保持不变）"
            }
        }
    }

    /** 手动重试:重置状态后重新入队(服务端幂等键不变)。 */
    fun retry(id: String) {
        viewModelScope.launch {
            deps.repo.resetForRetry(id)
            UploadScheduler.enqueue(getApplication(), id, deps.settingsRepo.snapshot().wifiOnly)
        }
    }

    /** 清除任务记录(只删记录,不动本地文件)。 */
    fun remove(id: String) {
        viewModelScope.launch { deps.repo.delete(id) }
    }

    companion object {
        fun stateLabel(state: String): String = when (state) {
            UploadTaskEntity.STATE_QUEUED -> "排队中"
            UploadTaskEntity.STATE_UPLOADING -> "上传中"
            UploadTaskEntity.STATE_RETRY_WAIT -> "等待重试"
            UploadTaskEntity.STATE_DONE -> "已上传"
            UploadTaskEntity.STATE_UNRESOLVED -> "待人工确认"
            else -> "失败"
        }
    }
}

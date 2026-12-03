package com.highlightrecorder.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.highlightrecorder.data.SettingsCorruptionSignal
import com.highlightrecorder.data.SettingsResetNoticeController
import com.highlightrecorder.upload.BaseUrlValidator
import com.highlightrecorder.upload.Deps
import com.highlightrecorder.upload.UploadCoordinator
import com.highlightrecorder.upload.UploadScheduler
import com.highlightrecorder.upload.UploadSettings
import com.highlightrecorder.upload.UploadSettingsUpdateResult
import com.highlightrecorder.upload.savedTarget
import com.highlightrecorder.upload.auth.DevicePairingClient
import com.highlightrecorder.upload.db.UploadTaskEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

class UploadViewModel(app: Application) : AndroidViewModel(app) {

    private val deps = Deps.get(app)

    val tasks: StateFlow<List<UploadTaskEntity>> = deps.repo.observeTasks()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val settings: StateFlow<UploadSettings> = deps.settingsRepo.settings
        .stateIn(viewModelScope, SharingStarted.Lazily, UploadSettings())

    /** 上传设置读取/保存错误(UI 错误色提示);null 表示当前无错误。 */
    private val _settingsError = MutableStateFlow<String?>(null)
    val settingsError: StateFlow<String?> = _settingsError

    /**
     * 上传设置 DataStore 文件损坏被重置为默认值的提示(错误色提示行);
     * null=无需提示。信号由 [SettingsCorruptionSignal] 进程级上报,
     * 一旦出现保持到进程结束(与内存态已回落默认值一致)。
     */
    val settingsResetNotice: StateFlow<String?> = SettingsResetNoticeController(
        SettingsCorruptionSignal.stores,
        viewModelScope,
    ).uploadNotice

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
        viewModelScope.launch {
            // 读取失败会让 settings fail-closed 为默认值;这里把原因暴露给 UI,
            // 避免与「用户主动关闭上传」混淆。
            deps.settingsRepo.readErrors.collect {
                _settingsError.value = SETTINGS_READ_ERROR
            }
        }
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
            try {
                val old = deps.settingsRepo.snapshot()
                when (val result = deps.settingsRepo.update(transform)) {
                    is UploadSettingsUpdateResult.Failure -> {
                        // 写入失败不半应用;错误展示给 UI,下一次成功保存时清除。
                        _settingsError.value = SETTINGS_SAVE_ERROR
                        return@launch
                    }
                    UploadSettingsUpdateResult.Success -> _settingsError.value = null
                }
                val next = deps.settingsRepo.snapshot()
                // WorkManager 约束在入队时固定:wifiOnly 变化需对 pending 任务重新入队,
                // 否则已排队任务一直沿用旧约束(如切"仅 Wi-Fi"后仍走流量/反之傻等 Wi-Fi)
                if (old.wifiOnly != next.wifiOnly) {
                    UploadCoordinator.onWifiOnlyChanged(getApplication(), next.wifiOnly)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 兜底:任何未预期异常都不得逃逸 viewModelScope(否则 → 主线程崩溃)
                _settingsError.value = SETTINGS_SAVE_ERROR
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
     * PATCH-APK-03b：单项确认改投。UI 把弹窗当时**冻结**的旧/新目标传进来，
     * 在 uploadMutex 内重读任务与当前绑定后校验：绑定已变、任务被其他路径
     * 改动、上传中/已完成一律拒绝——绝不把用户看到的目标替换成更新绑定。
     */
    fun retarget(id: String, expectedOld: com.highlightrecorder.upload.UploadTarget?, confirmedNew: com.highlightrecorder.upload.UploadTarget) {
        viewModelScope.launch {
            val ok = deps.uploadMutex.withLock {
                val task = deps.repo.byId(id) ?: return@withLock false
                val actualOld = task.savedTarget()
                val cur = deps.tokenStore.uploadSnapshot()?.target
                if (!com.highlightrecorder.upload.canRetarget(
                        taskState = task.state,
                        expectedOld = expectedOld,
                        actualOld = actualOld,
                        confirmedNew = confirmedNew,
                        currentTarget = cur,
                    )
                ) {
                    return@withLock false
                }
                deps.repo.retarget(id, confirmedNew)
            }
            if (ok) {
                UploadScheduler.enqueue(getApplication(), id, deps.settingsRepo.snapshot().wifiOnly)
                _retargetNotice.value = "已按确认目标重新入队"
            } else {
                _retargetNotice.value = "任务或绑定已变化，未改投；请刷新后重新确认"
            }
        }
    }

    /** 手动重试:重置状态后重新入队(服务端幂等键不变)。
     *  PATCH-APK-03b：上传中/已完成不得被重试路径回退。 */
    fun retry(id: String) {
        viewModelScope.launch {
            val task = deps.repo.byId(id) ?: return@launch
            if (task.state == UploadTaskEntity.STATE_UPLOADING ||
                task.state == UploadTaskEntity.STATE_DONE
            ) {
                return@launch
            }
            deps.repo.resetForRetry(id)
            UploadScheduler.enqueue(getApplication(), id, deps.settingsRepo.snapshot().wifiOnly)
        }
    }

    /** 清除任务记录(只删记录,不动本地文件)。上传中的任务拒绝删除（避免与 worker 竞争）。 */
    fun remove(id: String) {
        viewModelScope.launch {
            val task = deps.repo.byId(id) ?: return@launch
            if (task.state == UploadTaskEntity.STATE_UPLOADING) return@launch
            deps.repo.delete(id)
        }
    }

    companion object {
        private const val SETTINGS_SAVE_ERROR = "设置未能保存：存储不可写，请检查手机存储空间后重试"
        private const val SETTINGS_READ_ERROR = "设置读取失败：存储不可用，已回退默认配置"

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

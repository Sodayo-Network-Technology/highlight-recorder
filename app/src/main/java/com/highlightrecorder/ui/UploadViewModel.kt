package com.highlightrecorder.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.highlightrecorder.data.SettingsCorruptionSignal
import com.highlightrecorder.data.SettingsResetNoticeController
import com.highlightrecorder.upload.AndroidUploadRuntime
import com.highlightrecorder.upload.AuthProbeOutcome
import com.highlightrecorder.upload.Deps
import com.highlightrecorder.upload.LandedCheck
import com.highlightrecorder.upload.RetargetDecision
import com.highlightrecorder.upload.UploadCoordinator
import com.highlightrecorder.upload.UploadScheduler
import com.highlightrecorder.upload.UploadSettings
import com.highlightrecorder.upload.UploadSettingsUpdateResult
import com.highlightrecorder.upload.UploadTarget
import com.highlightrecorder.upload.UploadWaitKind
import com.highlightrecorder.upload.RetryResult
import com.highlightrecorder.upload.RetargetResult
import com.highlightrecorder.upload.RetargetService
import com.highlightrecorder.upload.checkLanded
import com.highlightrecorder.upload.decideRetarget
import com.highlightrecorder.upload.waitKindOf
import com.highlightrecorder.upload.auth.DevicePairingClient
import com.highlightrecorder.upload.auth.PairingCoordinator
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
        /** 配对时与网页端一致的设备名；旧数据缺失=null（不得用机型冒充）。 */
        val deviceName: String? = null,
        /** 服务端签发的可信接收位置（仅配对快照可用时非空）。 */
        val targetLabel: String? = null,
        val targetBase: String? = null,
        val targetId: String? = null,
        val ingestUri: String? = null,
    ) { val targetVerified: Boolean get() = !targetId.isNullOrBlank() && !targetBase.isNullOrBlank() }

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
        val snap = store.uploadSnapshot()
        _pairState.value = PairUiState(
            paired = store.isPaired(),
            deviceId = store.deviceId(),
            expiresAtMs = store.expiresAtMs(),
            deviceName = store.deviceName(),
            targetLabel = snap?.target?.label,
            targetBase = snap?.target?.base,
            targetId = snap?.target?.id,
            ingestUri = snap?.ingestUri,
        )
    }

    /**
     * 用网页端生成的配对码兑换设备 Token;成功即保存(Keystore 加密)。
     * 设备名必须与网页端发起配对时的名称一致(契约 §3.2,不符=403)。
     *
     * D-96：兑换地址取**调用方此刻显示的输入框内容** [typedAddress]，经
     * [PairingCoordinator] 先落盘、再读回核对，只用核对过的地址兑换；
     * 保存失败或读回不一致时不向任何站点兑换（不会退回旧地址）。
     * 配对码只在本次调用的参数里传递，调用方传完即清空输入框。
     */
    fun pair(pairCode: String, deviceName: String, typedAddress: String) {
        if (_pairState.value.busy) return
        viewModelScope.launch {
            val coordinator = PairingCoordinator(
                settingsRepo = deps.settingsRepo,
                exchangeAt = { base, code, name -> DevicePairingClient(base).exchange(code, name) },
                save = { result, base, name ->
                    // PATCH-APK-03：token 与「本次已验证的 base + 目标身份」同批落盘
                    deps.tokenStore.save(
                        token = result.token,
                        deviceId = result.deviceId,
                        ingestUri = result.ingestUri,
                        expiresAtMs = result.expiresAtMs,
                        pairBase = base.toString(),
                        ingestTargetId = result.ingestTargetId,
                        ingestTargetLabel = result.ingestTargetLabel,
                        deviceName = name,
                    )
                },
            )
            executePairing(
                state = _pairState,
                coordinator = coordinator,
                pairCode = pairCode,
                deviceName = deviceName,
                typedAddress = typedAddress,
                onSuccess = {
                    refreshPairState()
                    // 只恢复此前已确认、且目标等于本次绑定目标的任务;不碰这次手选的片段
                    UploadCoordinator.resumeAfterAuthRestored(getApplication())
                },
            )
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
                // 重新开启自动上传:此前因关闭而停在队列里的自动任务当场恢复调度
                if (!old.enabled && next.enabled) {
                    UploadCoordinator.onAutoUploadEnabled(getApplication())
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
    fun currentTarget(): UploadTarget? = deps.tokenStore.uploadSnapshot()?.target

    /** 队列页逐项操作的提示（结果；null=无）。 */
    private val _retargetNotice = MutableStateFlow<String?>(null)
    val retargetNotice: StateFlow<String?> = _retargetNotice

    fun clearRetargetNotice() { _retargetNotice.value = null }

    private fun notice(text: String) { _retargetNotice.value = text }

    private val taskActions by lazy {
        RetargetService(AndroidUploadRuntime(getApplication(), deps), deps.uploadMutex)
    }

    /**
     * 单项确认改投。UI 把弹窗当时**冻结**的旧/新目标传进来。全部规则在
     * [RetargetService]:绑定已变、任务被其他路径改动、上传中/已完成一律拒绝;
     * 新目标就是原目标时不改写快照、不新建任务;结果不明的任务先在原目标核实
     * 是否已落件,防改投造成重复。没有整队改投。
     */
    fun retarget(id: String, expectedOld: UploadTarget?, confirmedNew: UploadTarget) {
        viewModelScope.launch {
            notice(
                when (val r = taskActions.retarget(id, expectedOld, confirmedNew)) {
                    RetargetResult.NotFound -> "任务已不存在，未改投"
                    RetargetResult.UploadingOrDone -> "这一段正在上传或已上传，未改投"
                    RetargetResult.Changed -> "任务或绑定已变化，未改投；请刷新后重新确认"
                    is RetargetResult.SameTarget -> sameTargetText(r)
                    is RetargetResult.LandedMarkedDone -> "已在原目标找到这一段，已标记为已上传；未改投，也没有重复上传"
                    is RetargetResult.CannotVerify -> "无法确认这一段是否已在原目标落件（${r.reason}）；为避免重复上传，未改投"
                    is RetargetResult.Retargeted ->
                        if (r.verifiedNotLanded) "已在原目标确认未落件，已按新目标重新入队" else "已按确认目标重新入队"
                },
            )
        }
    }

    private fun sameTargetText(r: RetargetResult.SameTarget): String = when (r) {
        RetargetResult.SameTarget.Requeued -> "目标没有变化，已按原任务重新排队"
        is RetargetResult.SameTarget.AuthResumed -> authText(AuthProbeOutcome.ACCEPTED, r.released)
        RetargetResult.SameTarget.AuthTargetDiffers -> authText(AuthProbeOutcome.ACCEPTED, 0)
        is RetargetResult.SameTarget.AuthStillPaused -> authText(r.outcome, 0)
        RetargetResult.SameTarget.AuthNothing -> "没有需要恢复的暂停任务"
    }

    private fun authText(outcome: AuthProbeOutcome, released: Int): String = when (outcome) {
        AuthProbeOutcome.ACCEPTED ->
            if (released > 0) "凭据已通过验证，继续上传 $released 项" else "凭据已通过验证，但这一段的目标与当前绑定不同；请逐项确认改投"
        AuthProbeOutcome.REJECTED_AUTH -> "凭据仍被拒绝（设备可能已撤销，或账号被冻结、权限已回收），未上传"
        AuthProbeOutcome.NO_BINDING -> "尚未绑定设备，未上传；请先完成配对"
        AuthProbeOutcome.TARGET_INVALID -> "当前配对缺少可信目标，未上传；请重新配对"
        AuthProbeOutcome.NETWORK_ERROR, AuthProbeOutcome.REJECTED_OTHER -> "暂时无法验证凭据（网络或其他错误），这一段仍保持暂停"
    }

    /**
     * 手动重试:重置状态后重新入队(服务端幂等键不变)。上传中/已完成不得被重试路径回退;
     * 认证暂停的任务不走直接上传:「重试」=受限鉴权探测,凭据被接受才恢复。
     */
    fun retry(id: String) {
        viewModelScope.launch {
            notice(
                when (val r = taskActions.retry(id)) {
                    RetryResult.NotFound, RetryResult.Ignored -> return@launch
                    RetryResult.Requeued -> "已重新排队"
                    is RetryResult.AuthResumed -> authText(AuthProbeOutcome.ACCEPTED, r.released)
                    RetryResult.AuthTargetDiffers -> authText(AuthProbeOutcome.ACCEPTED, 0)
                    is RetryResult.AuthStillPaused -> authText(r.outcome, 0)
                    RetryResult.AuthNothing -> "没有需要恢复的暂停任务"
                },
            )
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

        /** 状态文案按持久化的状态与 hold 字段分类,不按 nextRetryAt 猜。 */
        fun stateLabel(task: UploadTaskEntity): String = when (waitKindOf(task)) {
            UploadWaitKind.DONE -> "已上传"
            UploadWaitKind.FAILED -> "失败"
            UploadWaitKind.AUTH_SUSPECT -> "认证已暂停"
            UploadWaitKind.AUTO_UPLOAD_OFF -> "自动上传已关闭"
            UploadWaitKind.TARGET_UNCLEAR -> "需确认目标"
            UploadWaitKind.RESULT_UNKNOWN -> "需确认结果"
            UploadWaitKind.NETWORK_BACKOFF -> "自动重试中"
            UploadWaitKind.RUNNABLE ->
                if (task.state == UploadTaskEntity.STATE_UPLOADING) "上传中" else "排队中"
        }
    }
}

/**
 * D-120 #5：执行一次配对并保证 `busy` 在成功、拒绝、未预期异常与协程取消时都能复位。
 * 纯 Kotlin，便于 JVM 单测（不依赖 Android/Keystore）；生产由 [UploadViewModel.pair] 调用。
 */
internal suspend fun executePairing(
    state: MutableStateFlow<UploadViewModel.PairUiState>,
    coordinator: PairingCoordinator,
    pairCode: String,
    deviceName: String,
    typedAddress: String,
    onSuccess: () -> Unit,
) {
    state.value = state.value.copy(busy = true, error = null)
    try {
        val outcome = try {
            coordinator.pair(pairCode, deviceName, typedAddress)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            // PairingCoordinator 已把业务失败映射为 Rejected；这里是最后的防线，
            // 确保任何未预期异常都不会逃出 viewModelScope。
            PairingCoordinator.Outcome.Rejected(
                PairingCoordinator.Reason.EXCHANGE_FAILED,
                "配对未完成：${e.message ?: e.javaClass.simpleName}",
            )
        }
        when (outcome) {
            is PairingCoordinator.Outcome.Success -> {
                onSuccess()
                state.value = state.value.copy(error = null)
            }
            is PairingCoordinator.Outcome.Rejected -> {
                state.value = state.value.copy(error = outcome.message)
            }
        }
    } catch (c: CancellationException) {
        throw c
    } catch (e: Exception) {
        state.value = state.value.copy(error = "配对未完成：${e.message ?: e.javaClass.simpleName}")
    } finally {
        state.value = state.value.copy(busy = false)
    }
}

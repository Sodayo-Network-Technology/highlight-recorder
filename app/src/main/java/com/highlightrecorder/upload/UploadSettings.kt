package com.highlightrecorder.upload

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.highlightrecorder.data.SettingsCorruptionSignal
import java.io.IOException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen

/**
 * 生产损坏处理:上报进程级重置信号(供设置页显示「已恢复默认值」提示)后恢复空
 * 配置(fail-closed:enabled=false、地址为空 → 上传被阻断,而不是让读取方崩溃;
 * 设备配对凭据在 DeviceTokenStore,不受影响)。重置行为本身不变。拆成 internal
 * 供 JVM 真路径测试复用同一 lambda(PreferenceDataStoreFactory.create + 预写坏字节)。
 */
internal val uploadSettingsCorruptionRecovery: (Throwable) -> Preferences = {
    SettingsCorruptionSignal.report(SettingsCorruptionSignal.Store.UPLOAD)
    emptyPreferences()
}

private val Context.uploadDataStore by preferencesDataStore(
    name = "upload_settings",
    corruptionHandler = ReplaceFileCorruptionHandler(uploadSettingsCorruptionRecovery),
)

/**
 * 云端上传配置(独立于录制设置的 DataStore 文件)。
 * 服务器地址必须通过 [BaseUrlValidator](仅 https 公网地址,对接协议 §9)。
 */
data class UploadSettings(
    val enabled: Boolean = false,
    val serverUrl: String = "",
    /** 开发/联调期静态令牌;正式版由设备授权(Device Token)取代。 */
    val token: String = "",
    val wifiOnly: Boolean = true,
    /** 上传成功后删除本地原件;默认保留双保险(计划书 §2.4)。 */
    val deleteAfterUpload: Boolean = false,
    /** Drive 内的目标取证目录。 */
    val targetFolder: String = "/手机取证",
) {
    val serverUrlValid: Boolean get() = BaseUrlValidator.validate(serverUrl) != null

    /** 三要素齐备才允许自动上传。 */
    val configured: Boolean get() = enabled && serverUrlValid && token.isNotBlank()

    /**
     * 队列自动调度闸:是否允许为 pending 任务自动(重新)入队/续传。
     * 与 onClipSaved/UploadWorker 的凭据判据一致——已配对设备(生产正路,
     * 静态令牌为空)也算齐备;[configured] 只认静态令牌,不能用于此场景。
     */
    fun canAutoQueue(paired: Boolean): Boolean =
        enabled && serverUrlValid && (paired || token.isNotBlank())

    /**
     * 单个任务是否允许执行:「保存后自动上传」只控制保存即入队;
     * 用户在片库显式挑段后创建的手动任务,即使自动上传关闭也应执行。
     * 目标是否可信仍由 UploadWorker 的 TargetGuard 独立判定。
     */
    fun canRunTask(manual: Boolean): Boolean = enabled || manual
}

/** [UploadSettingsRepository.update] 的结果;仅 [Success] 表示变换已落盘。 */
sealed interface UploadSettingsUpdateResult {
    data object Success : UploadSettingsUpdateResult
    data class Failure(val cause: Throwable) : UploadSettingsUpdateResult
}

/**
 * 云端上传配置仓库。
 *
 * 主构造接收可注入的 [DataStore](JVM 单元测试用测试替身);
 * 生产代码通过 [UploadSettingsRepository]`(Context)` 委托到
 * [Context.uploadDataStore]。DataStore 文件名与 key 保持不变。
 */
/** 设置读写的最小接口（配对编排与测试替身共用；生产实现是 [UploadSettingsRepository]）。 */
interface UploadSettingsAccess {
    suspend fun update(transform: (UploadSettings) -> UploadSettings): UploadSettingsUpdateResult
    suspend fun snapshot(): UploadSettings
}

class UploadSettingsRepository internal constructor(
    private val dataStore: DataStore<Preferences>,
) : UploadSettingsAccess {
    constructor(context: Context) : this(context.uploadDataStore)

    private object Keys {
        val ENABLED = booleanPreferencesKey("upload_enabled")
        val SERVER_URL = stringPreferencesKey("upload_server_url")
        val TOKEN = stringPreferencesKey("upload_token")
        val WIFI_ONLY = booleanPreferencesKey("upload_wifi_only")
        val DELETE_AFTER = booleanPreferencesKey("upload_delete_after")
        val TARGET_FOLDER = stringPreferencesKey("upload_target_folder")
    }

    private fun fromPrefs(p: androidx.datastore.preferences.core.Preferences) = UploadSettings(
        enabled = p[Keys.ENABLED] ?: false,
        serverUrl = p[Keys.SERVER_URL] ?: "",
        token = p[Keys.TOKEN] ?: "",
        wifiOnly = p[Keys.WIFI_ONLY] ?: true,
        deleteAfterUpload = p[Keys.DELETE_AFTER] ?: false,
        targetFolder = p[Keys.TARGET_FOLDER] ?: "/手机取证",
    )

    /**
     * 最近一次读取失败(供 UI 观察)。
     *
     * 读取失败时 [settings] 会 fail-closed 发出默认值,该事件让 UI 能区分
     * 「用户主动关闭上传」与「存储不可用」。replay=1 保证订阅晚于失败发生时
     * (catch 内 tryEmit)也能收到。
     */
    private val _readErrors = MutableSharedFlow<Throwable>(
        replay = 1,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val readErrors: SharedFlow<Throwable> = _readErrors

    /**
     * 设置流。
     *
     * 读取失败(IOException / CorruptionException)时:向 [readErrors] 上报,
     * 并发出 fail-closed 的默认 [UploadSettings](enabled=false、地址为空 → 上传阻断)。
     *
     * 可恢复失败按 200ms 起线性退避、封顶 5s **持续重订阅**底层冷流,成功即恢复
     * 真实值——既修复「catch 结束流后 UploadViewModel 的 stateIn 永不更新」,
     * 也保证存储持续不可读时不会「重试耗尽即抛出」打崩收集方(Codex P1)。
     * 需要一次性最新值时用 [snapshot]。
     */
    val settings: Flow<UploadSettings> = dataStore.data
        .map { fromPrefs(it) }
        .retryWhen { cause, attempt ->
            _readErrors.tryEmit(cause)
            emit(UploadSettings()) // 失败期间保持 fail-closed
            if (cause is IOException) {
                delay(minOf(READ_RETRY_BASE_DELAY_MS * (attempt + 1), READ_RETRY_MAX_DELAY_MS))
                true
            } else {
                false
            }
        }
        // 非 I/O 终止路径:上面已上报并 emit 默认值,这里只阻止异常逃逸到 stateIn。
        .catch { }

    override suspend fun snapshot(): UploadSettings = settings.first()

    /**
     * 写入设置。I/O 失败(含文件损坏)不向调用方抛出,以 [UploadSettingsUpdateResult]
     * 返回;失败时 DataStore 事务不提交,旧值保持不变。
     */
    override suspend fun update(
        transform: (UploadSettings) -> UploadSettings,
    ): UploadSettingsUpdateResult {
        return try {
            dataStore.edit { p ->
                val next = transform(fromPrefs(p))
                p[Keys.ENABLED] = next.enabled
                p[Keys.SERVER_URL] = next.serverUrl.trim()
                p[Keys.TOKEN] = next.token.trim()
                p[Keys.WIFI_ONLY] = next.wifiOnly
                p[Keys.DELETE_AFTER] = next.deleteAfterUpload
                p[Keys.TARGET_FOLDER] = next.targetFolder.trim()
            }
            UploadSettingsUpdateResult.Success
        } catch (e: CorruptionException) {
            // CorruptionException 是 IOException 的子类;单独捕获保留语义。
            // 生产环境已配置 ReplaceFileCorruptionHandler,正常不会走到这里。
            UploadSettingsUpdateResult.Failure(e)
        } catch (e: IOException) {
            UploadSettingsUpdateResult.Failure(e)
        }
    }

    private companion object {
        /** 线性退避基数:200/400/600…ms。 */
        const val READ_RETRY_BASE_DELAY_MS = 200L

        /** 持续不可读时的退避封顶,避免无限制拉长重试间隔。 */
        const val READ_RETRY_MAX_DELAY_MS = 5_000L
    }
}

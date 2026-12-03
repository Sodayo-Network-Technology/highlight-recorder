package com.highlightrecorder.data

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen

/**
 * 生产损坏处理:上报进程级重置信号(供设置页显示「已恢复默认值」提示)后恢复空
 * 配置(fail-closed:读取方得到 [RecordingSettings] 默认值,而不是让设置页/服务
 * 崩溃)。重置行为本身不变。拆成 internal 供 JVM 真路径测试复用同一 lambda
 * (PreferenceDataStoreFactory.create + 预写坏字节)。
 */
internal val recordingSettingsCorruptionRecovery: (Throwable) -> Preferences = {
    SettingsCorruptionSignal.report(SettingsCorruptionSignal.Store.RECORDING)
    emptyPreferences()
}

private val Context.dataStore by preferencesDataStore(
    name = "settings",
    corruptionHandler = ReplaceFileCorruptionHandler(recordingSettingsCorruptionRecovery),
)

/** [SettingsRepository.update] 的结果;仅 [Success] 表示变换已落盘。 */
sealed interface RecordingSettingsUpdateResult {
    data object Success : RecordingSettingsUpdateResult
    data class Failure(val cause: Throwable) : RecordingSettingsUpdateResult
}

/**
 * 设置持久化(DataStore)。服务启动时经 [SettingsHolder] 读取快照。
 *
 * 主构造接收可注入的 [DataStore](JVM 单元测试用测试替身);
 * 生产代码通过 [SettingsRepository]`(Context)` 委托到 [Context.dataStore]。
 * DataStore 文件名与 key 保持不变。
 */
class SettingsRepository internal constructor(
    private val dataStore: DataStore<Preferences>,
) {
    constructor(context: Context) : this(context.dataStore)

    private object Keys {
        val REWIND = intPreferencesKey("rewind_seconds")
        val RESOLUTION = intPreferencesKey("resolution_short_edge")
        val FPS = intPreferencesKey("frame_rate")
        val BITRATE = intPreferencesKey("video_bitrate_bps")
        val MIME = stringPreferencesKey("video_mime")
        val AUDIO = stringPreferencesKey("audio_source")
        val OVERLAY_ALPHA = floatPreferencesKey("overlay_alpha")
        val OVERLAY_SCALE = floatPreferencesKey("overlay_scale")
        val OVERLAY_EDGE = booleanPreferencesKey("overlay_edge_hide")
        val OVERLAY_HIDDEN = booleanPreferencesKey("overlay_hidden")
        val TRASH_DAYS = intPreferencesKey("trash_auto_delete_days")
    }

    private fun fromPrefs(p: Preferences) = RecordingSettings(
        rewindSeconds = p[Keys.REWIND] ?: 30,
        resolutionShortEdge = p[Keys.RESOLUTION] ?: 720,
        frameRate = p[Keys.FPS] ?: 30,
        videoBitrateBps = p[Keys.BITRATE] ?: 8_000_000,
        videoMime = p[Keys.MIME] ?: "video/avc",
        audioSource = p[Keys.AUDIO]?.let {
            runCatching { AudioSource.valueOf(it) }.getOrNull()
        } ?: AudioSource.INTERNAL,
        overlayAlpha = p[Keys.OVERLAY_ALPHA] ?: 0.85f,
        overlayScale = p[Keys.OVERLAY_SCALE] ?: 1.0f,
        overlayEdgeHide = p[Keys.OVERLAY_EDGE] ?: false,
        overlayHidden = p[Keys.OVERLAY_HIDDEN] ?: false,
        trashAutoDeleteDays = p[Keys.TRASH_DAYS] ?: 30,
    )

    private fun writeTo(p: MutablePreferences, s: RecordingSettings) {
        p[Keys.REWIND] = s.rewindSeconds
        p[Keys.RESOLUTION] = s.resolutionShortEdge
        p[Keys.FPS] = s.frameRate
        p[Keys.BITRATE] = s.videoBitrateBps
        p[Keys.MIME] = s.videoMime
        p[Keys.AUDIO] = s.audioSource.name
        p[Keys.OVERLAY_ALPHA] = s.overlayAlpha
        p[Keys.OVERLAY_SCALE] = s.overlayScale
        p[Keys.OVERLAY_EDGE] = s.overlayEdgeHide
        p[Keys.OVERLAY_HIDDEN] = s.overlayHidden
        p[Keys.TRASH_DAYS] = s.trashAutoDeleteDays
    }

    /**
     * 最近一次读取失败(供 UI 观察)。
     *
     * 读取失败时 [settings] 会 fail-closed 发出默认值;该事件让 UI 能区分
     * 「用户主动改设置」与「存储不可用」。replay=1 保证订阅晚于失败发生时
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
     * 并发出 fail-closed 的 [RecordingSettings] 默认值——即 [SettingsHolder]
     * 已使用的安全录制基线:内部音频(不需麦克风)、720p/30fps/8Mbps、30s 回退,
     * 服务在读取失败期间按此运行,不会因坏文件起不来。
     *
     * 可恢复失败(IOException,含 CorruptionException)按 200ms 起线性退避、封顶 5s
     * **持续重订阅**底层冷流,成功即恢复真实值——既修复「catch 结束流后
     * MainViewModel 的 eager stateIn 永不更新」,也保证存储持续不可读时不会
     * 「重试耗尽即抛出」打崩收集方(Codex P1)。
     */
    val settings: Flow<RecordingSettings> = dataStore.data
        .map { fromPrefs(it) }
        .retryWhen { cause, attempt ->
            _readErrors.tryEmit(cause)
            emit(RecordingSettings()) // 失败期间保持 fail-closed
            if (cause is IOException) {
                delay(minOf(READ_RETRY_BASE_DELAY_MS * (attempt + 1), READ_RETRY_MAX_DELAY_MS))
                true
            } else {
                false
            }
        }
        // 非 I/O 终止路径:上面已上报并 emit 默认值,这里只阻止异常逃逸到 stateIn。
        .catch { }

    /**
     * 写入设置。I/O 失败(含文件损坏)不向调用方抛出,以
     * [RecordingSettingsUpdateResult] 返回;失败时 DataStore 事务不提交,旧值保持不变。
     */
    suspend fun update(
        transform: (RecordingSettings) -> RecordingSettings,
    ): RecordingSettingsUpdateResult {
        return try {
            dataStore.edit { p ->
                writeTo(p, transform(fromPrefs(p)))
            }
            RecordingSettingsUpdateResult.Success
        } catch (e: CorruptionException) {
            // CorruptionException 是 IOException 的子类;单独捕获保留语义。
            // 生产环境已配置 ReplaceFileCorruptionHandler,正常不会走到这里。
            RecordingSettingsUpdateResult.Failure(e)
        } catch (e: IOException) {
            RecordingSettingsUpdateResult.Failure(e)
        }
    }

    private companion object {
        /** 线性退避基数:200/400/600…ms。 */
        const val READ_RETRY_BASE_DELAY_MS = 200L

        /** 持续不可读时的退避封顶,避免无限制拉长重试间隔。 */
        const val READ_RETRY_MAX_DELAY_MS = 5_000L
    }
}

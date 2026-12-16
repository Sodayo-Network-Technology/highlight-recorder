package com.highlightrecorder.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.highlightrecorder.buffer.ClipWriter
import com.highlightrecorder.buffer.EncodedPacket
import com.highlightrecorder.buffer.VideoSegment
import com.highlightrecorder.capture.CapturePipeline
import com.highlightrecorder.capture.FaultInjection
import com.highlightrecorder.capture.WatchdogPolicy
import com.highlightrecorder.data.FileLogger
import com.highlightrecorder.data.SettingsHolder
import com.highlightrecorder.data.needsMic
import com.highlightrecorder.overlay.OverlayManager
import com.highlightrecorder.ui.CaptureAudioState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 前台录制服务:持有 MediaProjection 与采集管线。
 *
 * 启动方式:Activity 先走 MediaProjection 同意流程,把 resultCode/data
 * 以 [ACTION_START] 传入;Android 14+ 要求先 startForeground 再取投影。
 */
class RecordingService : Service() {

    companion object {
        private const val TAG = "RecordingService"
        const val ACTION_START = "com.highlightrecorder.action.START"
        const val ACTION_STOP = "com.highlightrecorder.action.STOP"
        const val ACTION_SAVE = "com.highlightrecorder.action.SAVE"
        const val ACTION_REFRESH_OVERLAY = "com.highlightrecorder.action.REFRESH_OVERLAY"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val CHANNEL_ID = "recording"
        private const val NOTIF_ID = 1001

        val state = MutableStateFlow<State>(State.Idle)
        val bufferedSeconds = MutableStateFlow(0)
        /** 本次录制开始时刻（D-95：区分运行时间/内部缓冲/可保存上限）；0=未运行。 */
        val startedAtMs = MutableStateFlow(0L)
        val savedEvents = MutableSharedFlow<SavedEvent>(extraBufferCapacity = 4)

        /**
         * D-96：现在按「保存」能得到的画面秒数（整秒）。按缓冲里实际分片范围计算：
         * 刚开始录、缓冲不足设定长度时如实显示较小值；没有可保存的帧为 0。
         * 与 [bufferedSeconds]（内部缓冲，可略长于回录长度）不是一回事。
         */
        val savableSeconds = MutableStateFlow(0)

        /**
         * D-96：本次采集实际启用的音频（服务按真实结果发布；未录制为 null）。
         * 界面不得在缺失这份反馈时断言已录到声音。
         */
        val captureAudio = MutableStateFlow<CaptureAudioState?>(null)

        /** D-96：最近一次保存的真实结果（成片实际时长），首页用它反馈；进程内保留最近一条。 */
        val lastSaved = MutableStateFlow<SavedEvent?>(null)

        /**
         * D-96：录制期间悬浮球现在是否画得出来。
         * 系统只在本次投屏会话期间放行悬浮窗，设置页读到的权限并不代表录制中的实际情况；
         * 录制中每秒按实际判定更新，未录制为 false。
         */
        val overlayUsable = MutableStateFlow(false)

        fun startIntent(context: Context, resultCode: Int, data: Intent): Intent =
            Intent(context, RecordingService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** 一次保存的输入：点保存那一刻从缓冲取出的内容（只拷引用，编码与录制不中断）。 */
    private class SaveJob(
        val video: List<VideoSegment>,
        val audio: List<EncodedPacket>,
        val videoFormat: MediaFormat,
        val audioFormat: MediaFormat?,
        val warning: String?,
    )

    /** 缓冲里没有可保存的画面：与写盘失败区分，不算保存出错。 */
    private class EmptyBufferException : Exception("缓冲为空,无法保存(录制可能已中断)")

    /** 一次保存写完的结果：成片 + 点保存那一刻算出的画面截止提示。 */
    private class Written(val result: ClipWriter.Result, val warning: String?)

    /** 采集 / 保存 / 停止的编排；真实动作在下面的 Host 里。 */
    private val session = RecordingSession(scope, Dispatchers.IO, object : RecordingSession.Host<SaveJob, Written> {
        override fun takeSnapshot(): SaveJob? {
            val p = pipeline ?: run {
                Log.w(TAG, "save ignored: capture already stopped")
                return null
            }
            val settings = SettingsHolder.current
            val videoFormat = p.videoFormat ?: run {
                Log.w(TAG, "save ignored: no video format yet")
                return null
            }
            // 保存瞬间判定成片画面是否已截止:重启后零输出且空档≥2s 才提示,
            // 静止画面(重启后有补推帧)与短故障恢复后均不提示。
            val idleMs = p.videoIdleMs()
            val restartNoOutput = p.restartProducedNoOutput
            val saveWarning = WatchdogPolicy.staleVideoNotice(idleMs, restartNoOutput)
            FileLogger.log(
                TAG,
                "save stale check: idleMs=$idleMs restartNoOutput=$restartNoOutput " +
                    "warning=${saveWarning ?: "none"}",
            )
            val (video, audio) = p.snapshot(settings.rewindSeconds * 1_000_000L)
            return SaveJob(video, audio, videoFormat, p.audioFormat, saveWarning)
        }

        override suspend fun write(job: SaveJob): Written {
            if (job.video.isEmpty()) {
                // 缓冲为空也要给用户明确反馈(此前静默返回,用户以为按钮坏了)
                Log.w(TAG, "buffer empty, nothing to save")
                FileLogger.log(TAG, "save ignored: video buffer empty")
                throw EmptyBufferException()
            }
            // TEST-ONLY(debug 变体)：写盘前的可控延迟，用于在真实设备上稳定复现
            // 「保存进行中长按停止」；rc/release 变体没有该能力（恒为 0）。
            FaultInjection.refresh()
            val testDelayMs = FaultInjection.saveWriteDelayMs()
            if (testDelayMs > 0) {
                FileLogger.log(TAG, "TEST-ONLY save delay ${testDelayMs}ms before muxing")
                delay(testDelayMs)
            }
            return Written(
                ClipWriter.write(
                    this@RecordingService, job.video, job.audio, job.videoFormat,
                    if (job.audio.isEmpty()) null else job.audioFormat,
                ),
                job.warning,
            )
        }

        override fun stopCapture() {
            FileLogger.log(TAG, "recording stopped")
            cleanup()
        }

        override fun onStateChanged(phase: RecordingSession.Phase) {
            state.value = when (phase) {
                RecordingSession.Phase.IDLE -> State.Idle
                RecordingSession.Phase.RECORDING -> State.Recording
                RecordingSession.Phase.SAVING -> State.Saving
                RecordingSession.Phase.STOPPED_SAVING -> State.StoppedSaving
            }
        }

        override fun onStoppedWhileSaving() {
            // 采集已停、写盘未完：通知栏如实说明，不再显示「录制中」
            FileLogger.log(TAG, "capture stopped while saving; write continues")
            updateNotification("已停止回录,正在保存刚才的片段")
        }

        override suspend fun onSaved(written: Written) {
            val result = written.result
            val saveWarning = written.warning
            val saved = SavedEvent(result.uri.toString(), result.durationMs, saveWarning)
            lastSaved.value = saved
            savedEvents.tryEmit(saved)
            // 云端上传:文件已落盘 → 任务入库 → 入队(顺序不可倒,失败不影响保存)
            com.highlightrecorder.upload.UploadCoordinator.onClipSaved(
                this@RecordingService, result.uri, result.sizeBytes, result.durationMs,
            )
            updateNotification(savedText(result.durationMs, saveWarning))
        }

        override suspend fun onSaveFailed(t: Throwable) {
            if (t is EmptyBufferException) {
                updateNotification(t.message ?: "缓冲为空,无法保存")
                android.widget.Toast.makeText(
                    this@RecordingService,
                    "缓冲为空,无法保存,请留意通知栏录制状态",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
                return
            }
            Log.e(TAG, "save failed", t)
            // R42：存储不足等失败给可操作中文提示；不只写通知栏，同时 Toast，
            // 避免用户在全屏游戏里错过保存失败。
            val msg = if (t is ClipWriter.ClipWriteException) {
                t.message ?: "保存失败,请重试"
            } else {
                "保存失败: ${t.message ?: t.javaClass.simpleName}"
            }
            updateNotification(msg)
            android.widget.Toast.makeText(
                this@RecordingService, msg, android.widget.Toast.LENGTH_LONG,
            ).show()
        }

        override fun onSessionEnded() {
            bufferedSeconds.value = 0
            startedAtMs.value = 0L
            savableSeconds.value = 0
            captureAudio.value = null
            overlayUsable.value = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    })

    sealed class State {
        data object Idle : State()
        data object Recording : State()
        data object Saving : State()

        /** 采集已停（用户停止/投屏被系统收回），正在保存的片段还在写盘。 */
        data object StoppedSaving : State()
        data class Error(val message: String) : State()
    }

    /** 最近一次保存结果(UI/悬浮窗用于弹提示)。[warning] 非空表示成片画面已截止。 */
    data class SavedEvent(
        val uri: String,
        val durationMs: Long,
        val warning: String? = null,
    )


    private var pipeline: CapturePipeline? = null
    private var projection: MediaProjection? = null
    private var ticker: Job? = null
    private var overlay: OverlayManager? = null

    /** 降级状态:低电量/低内存时码率减半,恢复时还原。 */
    private var degraded = false

    private val batteryReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (pipeline == null) return
            when (intent.action) {
                Intent.ACTION_BATTERY_LOW -> degrade("电量低,已降低录制码率")
                Intent.ACTION_BATTERY_OKAY -> restore()
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (pipeline == null) return
        when {
            level >= TRIM_MEMORY_RUNNING_CRITICAL -> {
                updateNotification("内存不足,已暂停录制")
                session.requestStop()
            }
            level >= TRIM_MEMORY_RUNNING_LOW -> degrade("内存不足,已降低录制码率")
        }
    }

    private fun degrade(reason: String) {
        if (degraded) return
        degraded = true
        val halved = SettingsHolder.current.videoBitrateBps / 2
        pipeline?.adjustBitrate(halved)
        pipeline?.requestKeyFrame()
        updateNotification(reason)
        Log.i(TAG, "degraded: $reason")
    }

    private fun restore() {
        if (!degraded) return
        degraded = false
        pipeline?.adjustBitrate(SettingsHolder.current.videoBitrateBps)
        pipeline?.requestKeyFrame()
        updateNotification("回录运行中")
        Log.i(TAG, "restored from degraded")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                if (data == null) {
                    // R42：进程被杀后系统补发的重建 intent 没有授权数据（旧
                    // START_STICKY 路径）。MediaProjection 不能跨进程恢复，且
                    // startForegroundService 后不调 startForeground 会被系统判
                    // 超时崩溃——先以前台身份收尾再停止，不留悬空服务。
                    startForegroundWithType(false)
                    fail("缺少 MediaProjection 授权数据,请重新开始录制")
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    startRecording(resultCode, data)
                }
            }
            ACTION_STOP -> if (!session.requestStop()) {
                // 重复停止/会话已结束：只记实际阶段，不谎报「未录制」
                FileLogger.log(TAG, "stop ignored: phase=${session.phase}")
            }
            ACTION_SAVE -> if (!session.requestSave()) {
                FileLogger.log(TAG, "save ignored: phase=${session.phase}")
            }
            ACTION_REFRESH_OVERLAY -> refreshOverlay()
            else -> {
                Log.w(TAG, "unknown/null action: ${intent?.action}")
                if (intent?.action == null) {
                    // 系统重建的裸服务：没有投影授权，无法恢复录制。直接停止，
                    // 避免无前台通知的进程被系统当作前台服务超时处理。
                    stopSelf()
                }
            }
        }
        // 录制强依赖每次会话的 MediaProjection 授权，进程重建无法自愈；
        // START_STICKY 只会带来“无授权空服务”的重启循环。
        return START_NOT_STICKY
    }

    private fun startRecording(resultCode: Int, data: Intent) {
        if (pipeline != null) {
            Log.w(TAG, "already recording")
            return
        }
        if (session.phase != RecordingSession.Phase.IDLE) {
            // 上一段已经停止采集、但还在写盘：不能再开一路采集，
            // 否则旧保存写完时会按旧会话收尾，把新录制一起停掉。
            FileLogger.log(TAG, "start refused: phase=${session.phase}")
            startForegroundWithType(false)
            android.widget.Toast.makeText(
                this, "上一段仍在保存,请稍后再开始", android.widget.Toast.LENGTH_SHORT,
            ).show()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val rawSettings = SettingsHolder.current
        // R42：麦克风权限可能在保存后被系统回收（或换机恢复设置）。AudioSource
        // 需要 MIC 但无 RECORD_AUDIO 时，Android 14+ 以 microphone 前台类型
        // startForeground 会直接 SecurityException，导致整场录制起不来。
        // 这里降级为内部音频并保留可见提示，而不是让用户面对一个启动失败。
        val micGranted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val micFallback = rawSettings.audioSource.needsMic() && !micGranted
        val settings = if (micFallback) {
            FileLogger.log(TAG, "RECORD_AUDIO missing; fallback INTERNAL audio")
            rawSettings.copy(audioSource = com.highlightrecorder.data.AudioSource.INTERNAL)
        } else {
            rawSettings
        }
        captureAudio.value = CaptureAudioState(
            settingAtStart = rawSettings.audioSource,
            requested = settings.audioSource,
            effective = null,
            unavailableReason = null,
            packetsEmitted = 0L,
        )
        // 分阶段打标:部分机型框架层异常 message 为 null,
        // 带阶段 + 异常类型才能从用户反馈定位问题
        var stage = "前台服务启动"
        try {
            startForegroundWithType(settings.audioSource.needsMic())

            stage = "获取屏幕录制授权"
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val proj = mpm.getMediaProjection(resultCode, data)
            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.w(TAG, "projection stopped by system")
                    session.requestStop()
                }
            }, null)
            projection = proj

            stage = "编码器初始化"
            val p = CapturePipeline(this, settings, proj)
            p.listener = object : CapturePipeline.Listener {
                override fun onError(t: Throwable) {
                    Log.e(TAG, "pipeline error", t)
                    fail("编码出错: ${describe(t)}")
                }

                override fun onVideoFormat(format: MediaFormat) = Unit

                override fun onRotationChanged() {
                    // 重建悬浮窗并钳制回屏幕内,防止旋转后坐标出屏"消失"
                    FileLogger.log(TAG, "onRotationChanged: rebuild overlay")
                    try {
                        overlay?.hide()
                        overlay = OverlayManager(this@RecordingService)
                        showOverlay()
                    } catch (t: Throwable) {
                        FileLogger.log(TAG, "overlay rebuild failed", t)
                    }
                    updateNotification("屏幕方向变化,缓冲已重新开始")
                }

                override fun onAudioUnavailable(reason: String) {
                    // 音频失败不再静默:通知栏常驻提示,避免用户录完才发现无声
                    FileLogger.log(TAG, "audio unavailable: $reason")
                    updateNotification("音频不可用,已静音录制($reason)")
                }
            }
            p.start()
            pipeline = p
            session.captureStarted()
            startedAtMs.value = System.currentTimeMillis()
            startTicker()
            showOverlay()
            publishOverlayUsable()
            degraded = false
            runCatching {
                registerReceiver(batteryReceiver, android.content.IntentFilter().apply {
                    addAction(Intent.ACTION_BATTERY_LOW)
                    addAction(Intent.ACTION_BATTERY_OKAY)
                })
            }
            scope.launch {
                savedEvents.collect { ev ->
                    android.widget.Toast.makeText(
                        this@RecordingService,
                        savedText(ev.durationMs, ev.warning),
                        if (ev.warning != null) android.widget.Toast.LENGTH_LONG
                        else android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            FileLogger.log(TAG, "recording started, rewind=${settings.rewindSeconds}s")
            publishCaptureAudio(p)
            if (micFallback) {
                updateNotification("麦克风权限缺失,已改用内部音频录制(可在设置页授权后重开)")
            }
        } catch (t: Throwable) {
            FileLogger.log(TAG, "start failed at stage=$stage", t)
            cleanup()
            fail("启动失败[$stage]: ${describe(t)}")
        }
    }

    /** 异常描述:类型 + message + 原因链,避免框架层 message 为 null 时无从下手。 */
    private fun describe(t: Throwable): String {
        val chain = generateSequence(t) { it.cause }
            .joinToString(" ← ") { "${it.javaClass.simpleName}(${it.message ?: "无详情"})" }
        return chain
    }

    /** 悬浮球现在能否画出：按系统在本次投屏会话里的实际判定，不按设置页里的缓存权限。 */
    private fun publishOverlayUsable() {
        overlayUsable.value = overlay?.canDraw() == true
    }

    /** 把管线里真实的音频采集结果发布给界面（ticker 每 500ms 刷新一次）。 */
    private fun publishCaptureAudio(p: CapturePipeline?) {
        val prev = captureAudio.value ?: return
        if (p == null) {
            captureAudio.value = prev.copy(effective = null, unavailableReason = "采集已停止")
            return
        }
        captureAudio.value = prev.copy(
            effective = p.effectiveAudioSource,
            unavailableReason = p.audioUnavailableReason,
            packetsEmitted = p.audioPacketsEmitted.get(),
        )
    }

    /** 保存成功文案:画面停滞时追加说明;正常保存保持原文案不变。 */
    private fun savedText(durationMs: Long, warning: String?): String {
        val base = "已保存 %.1f 秒高光".format(durationMs / 1000f)
        return if (warning != null) "$base（$warning）" else base
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            var tick = 0
            while (isActive) {
                bufferedSeconds.value = ((pipeline?.videoBuffer?.bufferedDurationUs ?: 0L) / 1_000_000L).toInt()
                // D-96：可保存长度按实际能取到的分片范围算，不用设定值冒充
                val windowUs = SettingsHolder.current.rewindSeconds * 1_000_000L
                savableSeconds.value = ((pipeline?.savableDurationUs(windowUs) ?: 0L) / 1_000_000L).toInt()
                    .coerceIn(0, SettingsHolder.current.rewindSeconds)
                publishCaptureAudio(pipeline)
                // 悬浮球能否画出随投屏会话变化：每秒按实际判定核对一次
                if (tick++ % 2 == 0) publishOverlayUsable()
                checkVideoStall()
                delay(500)
            }
        }
    }

    /**
     * 看门狗:画面编码停滞时静默恢复编码器(复用 VirtualDisplay,无需重新授权)。
     *
     * I-12:画面静止(不含动态内容)时编码器无输出属正常现象,不是故障——
     * 此前弹「检测到画面中断」「录制异常」通知会误导用户以为录制已损坏;
     * 且重启路径现在保留回录缓冲,恢复对用户完全透明。退避节流(10s→20s→
     * 40s→60s 封顶)在管线内处理,这里只负责触发。
     */
    private fun checkVideoStall() {
        val p = pipeline ?: return
        if (state.value != State.Recording) return
        // TEST-ONLY:debug 构建轮询故障注入开关;rc/release 为 no-op
        FaultInjection.refresh()
        if (!p.videoStalled()) return
        FileLogger.log(TAG, "watchdog: video stalled, attempting silent recovery")
        p.recoverEncoder()
    }

    private fun cleanup() {
        ticker?.cancel()
        ticker = null
        overlay?.hide()
        overlay = null
        runCatching { unregisterReceiver(batteryReceiver) }
        degraded = false
        try {
            pipeline?.stop()
        } catch (t: Throwable) {
            Log.w(TAG, "pipeline stop", t)
        }
        pipeline = null
        try {
            projection?.stop()
        } catch (_: Throwable) {
        }
        projection = null
    }

    private fun fail(message: String) {
        FileLogger.log(TAG, "FAIL: $message")
        state.value = State.Error(message)
        // 采集没有在运行：不留「正在采集」的旧反馈
        captureAudio.value = null
        savableSeconds.value = 0
        overlayUsable.value = false
        updateNotification(message)
    }

    // ---- 悬浮窗 ----

    private fun showOverlay() {
        if (overlay == null) overlay = OverlayManager(this)
        overlay?.show()
        overlay?.setRecordingState(true)
    }

    /** 设置变更后重建悬浮窗(隐藏开关/透明度/大小实时生效);未在录制则服务自停。 */
    private fun refreshOverlay() {
        if (pipeline == null) {
            stopSelf()
            return
        }
        overlay?.hide()
        overlay = OverlayManager(this)
        showOverlay()
    }

    // ---- 前台服务与通知 ----

    private fun startForegroundWithType(withMic: Boolean) {
        createChannel()
        val notification = buildNotification("回录运行中")
        if (Build.VERSION.SDK_INT >= 29) {
            val type = if (withMic) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            startForeground(NOTIF_ID, notification, type)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "SODAYO 取证", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun buildNotification(text: String): Notification {
        val savePi = PendingIntent.getService(
            this, 1,
            Intent(this, RecordingService::class.java).setAction(ACTION_SAVE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPi = PendingIntent.getService(
            this, 2,
            Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openPi = PendingIntent.getActivity(
            this, 3,
            packageManager.getLaunchIntentForPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("SODAYO 取证")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentIntent(openPi)
            .addAction(Notification.Action.Builder(null, "保存回放", savePi).build())
            .addAction(Notification.Action.Builder(null, "停止", stopPi).build())
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    override fun onDestroy() {
        cleanup()
        scope.cancel()
        super.onDestroy()
    }
}

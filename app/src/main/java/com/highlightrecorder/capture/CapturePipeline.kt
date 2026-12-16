package com.highlightrecorder.capture

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.Surface
import com.highlightrecorder.buffer.AudioRingBuffer
import com.highlightrecorder.buffer.EncodedPacket
import com.highlightrecorder.buffer.RingSegmentBuffer
import com.highlightrecorder.buffer.VideoSegment
import com.highlightrecorder.data.AudioSource
import com.highlightrecorder.data.FileLogger
import com.highlightrecorder.data.RecordingSettings

/**
 * 采集管线:MediaProjection → VirtualDisplay → VideoEncoder → 环形缓冲。
 * 音频(可选)经 [AudioCaptureEncoder] → 音频环形缓冲。
 *
 * 分辨率遵循当前屏幕旋转方向(横屏游戏录横屏);旋转变化时自动重启编码器
 * (缓冲清空, GOP 边界处无缝继续);超出编码器能力上限时自动等比缩小。
 */
class CapturePipeline(
    private val context: Context,
    private val settings: RecordingSettings,
    private val projection: MediaProjection,
) {
    companion object {
        private const val TAG = "CapturePipeline"
        private const val SLACK_SECONDS = 2
    }

    interface Listener {
        fun onError(t: Throwable)
        /** 编码器输出格式就绪(含 csd),保存剪辑需要。 */
        fun onVideoFormat(format: MediaFormat)
        /** 屏幕旋转导致编码器重启(缓冲已清空)。 */
        fun onRotationChanged()
        /** 音频采集初始化失败或运行中出错(录制继续,但成品无声)。 */
        fun onAudioUnavailable(reason: String)
    }

    var listener: Listener? = null

    val videoBuffer = RingSegmentBuffer(
        capacityUs = (settings.rewindSeconds + SLACK_SECONDS) * 1_000_000L,
        // 字节安全阀按码率动态计算:预估(码率×保留时长)的 1.5 倍,保底 300MB、封顶 768MB。
        // 固定 300MB 在 2K@120fps 高码率下会被 VBR 峰值触发,把 60s 回退截短成 40~50s。
        maxBytes = minOf(
            768L * 1024 * 1024,
            maxOf(
                300L * 1024 * 1024,
                settings.videoBitrateBps / 8L * (settings.rewindSeconds + SLACK_SECONDS) * 3 / 2,
            ),
        ).toInt(),
    ).apply {
        onByteBudgetEvict = { total ->
            FileLogger.log(TAG, "byte budget evict: buffer=${total / 1024 / 1024}MB, VBR 峰值超预估,回退时长被临时缩短")
        }
    }
    val audioBuffer = AudioRingBuffer((settings.rewindSeconds + SLACK_SECONDS) * 1_000_000L)

    /**
     * D-96：本次采集实际在用的音频来源（供界面如实告知）。
     * null=没有在采集音频（设置为静音、初始化失败或运行中出错）；此时 [audioUnavailableReason]
     * 给出原因。混音退化（内录或麦克风一路不可用）时为实际剩下的那一路。
     */
    @Volatile
    var effectiveAudioSource: AudioSource? = null
        private set

    @Volatile
    var audioUnavailableReason: String? = null
        private set

    /** 已编码输出的音频包数量；为 0 时界面不得断言「已录到声音」。 */
    val audioPacketsEmitted = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    var videoFormat: MediaFormat? = null
        private set

    @Volatile
    var audioFormat: MediaFormat? = null
        private set

    private var encoder: VideoEncoder? = null
    private var audioEncoder: AudioCaptureEncoder? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var lastRotation: Int = Surface.ROTATION_0

    /** 最近一次收到视频编码包的时间(nanoTime),看门狗用。 */
    @Volatile
    private var lastVideoPacketNs = 0L

    /**
     * 最近一个**真正进入回录缓冲**的视频包时间(nanoTime)。
     * 与 [lastVideoPacketNs] 不同:后者在编码器重启时会被宽限重置,不能代表
     * 画面内容的新鲜度;本字段只在 [onVideoOutputPacket] 更新,用于判断
     * 保存时成片画面已经停滞多久。
     */
    @Volatile
    private var lastBufferedPacketNs = 0L

    /** 上次编码器重启时间(ms),限频防止显示事件风暴导致反复重启。 */
    @Volatile
    private var lastRestartMs = 0L

    // ---- 看门狗恢复:保留缓冲策略(I-12) ----

    /** 缓冲中最后一个视频包 PTS;重启保留缓冲后用于 PTS 单调守卫。 */
    @Volatile
    private var lastBufferedVideoPtsUs = Long.MIN_VALUE

    /** 看门狗重启前的 csd(取自 videoFormat),供重启后 onOutputFormat 对比。 */
    @Volatile
    private var keepRestartPrevCsd0: ByteArray? = null

    @Volatile
    private var keepRestartPrevCsd1: ByteArray? = null

    /** csd 守卫挂起:看门狗保留缓冲重启后,等新编码器的 onOutputFormat 来判定。 */
    @Volatile
    private var keepRestartGuardActive = false

    /** PTS 守卫挂起:看门狗保留缓冲重启后,等首个新包检查时基是否一致。 */
    @Volatile
    private var ptsGuardActive = false

    /** 重启后「无输出」判定状态；必须在重启编码器之前 begin()。 */
    private val recoveryGate = RecoveryGate()

    /** 连续恢复失败(无持续输出)次数;输出持续恢复即清零。 */
    @Volatile
    private var failedRecoveries = 0

    @Volatile
    var running = false
        private set

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || !running) return
            val dm = context.getSystemService(DisplayManager::class.java)
            val rot = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: return
            FileLogger.log(TAG, "onDisplayChanged rot=$rot last=$lastRotation running=$running")
            if (rot != lastRotation) {
                lastRotation = rot
                // 0°↔180° 这类分辨率不变的旋转直接跳过,不必重启编码器
                val (w, h) = resolveSize()
                if (w == currentWidth && h == currentHeight) {
                    FileLogger.log(TAG, "rotation changed but size unchanged, skip restart")
                    return
                }
                FileLogger.log(TAG, "rotation changed, restarting encoder ${w}x$h")
                restartEncoder(keepBuffer = false)
            }
        }
    }

    fun start() {
        check(!running) { "pipeline already running" }
        lastRotation = currentRotation()
        startVideo()
        startAudio()
        running = true
        context.getSystemService(DisplayManager::class.java)
            ?.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        FileLogger.log(TAG, "pipeline started audio=${settings.audioSource} size=${currentWidth}x$currentHeight rotation=$lastRotation")
    }

    /** 取最近 [windowUs] 的视频分片与对齐音频帧快照。 */
    fun snapshot(windowUs: Long): Pair<List<VideoSegment>, List<EncodedPacket>> =
        videoBuffer.snapshot(windowUs) to audioBuffer.snapshot(0L)

    fun requestKeyFrame() = encoder?.requestKeyFrame()

    /** 运行中调整码率(降级用)。 */
    fun adjustBitrate(bps: Int) = encoder?.adjustBitrate(bps)

    /** 画面采集是否已停滞([stallMs] 毫秒内没有任何编码包)。 */
    fun videoStalled(stallMs: Long = 3_000): Boolean {
        if (!running) return false
        val last = lastVideoPacketNs
        if (last <= 0) return false
        return (System.nanoTime() - last) / 1_000_000 > stallMs
    }

    /**
     * 距离最后一个真正进入缓冲的视频包的毫秒数。
     * 未录制或尚无视频包返回 null。保存时用于判断成片画面是否已截止在过去。
     */
    fun videoIdleMs(): Long? {
        val last = lastBufferedPacketNs
        if (!running || last <= 0L) return null
        return ((System.nanoTime() - last) / 1_000_000L).coerceAtLeast(0L)
    }

    /**
     * 看门狗重启后至今一个输出包都没有(真故障),可与「静止画面重启后补推帧」区分。
     * 仅在 [recoverEncoder] 执行过一次重启后才可能为 true。
     */
    val restartProducedNoOutput: Boolean
        get() = recoveryGate.awaiting && recoveryGate.packets == 0

    /**
     * 看门狗触发的编码器恢复:重启编码器(复用 VirtualDisplay),**保留回录缓冲**。
     *
     * I-12:画面静止时编码器无输出会被误判为中断,此时清空缓冲会把静止前的
     * 回录内容全部丢掉。改为保留缓冲,兼容性风险由守卫处理:
     *  - csd 守卫:新编码器 onOutputFormat 的 csd-0/csd-1 与重启前不一致才清空;
     *  - PTS 守卫:重启后首个新包 PTS 明显回跳(时基不一致)才清空。
     * 旋转重启(尺寸变更)仍走 [restartEncoder](keepBuffer=false) 无条件清空。
     *
     * 退避:连续恢复失败(重启后仍无输出)按 10s→20s→40s→60s 封顶递增间隔;
     * 恢复输出后计数清零。
     * @return true 表示本次执行了重启
     */
    @Synchronized
    fun recoverEncoder(): Boolean {
        if (!running || virtualDisplay == null) return false
        val now = System.currentTimeMillis()
        if (now - lastRestartMs < WatchdogPolicy.backoffDelayMs(failedRecoveries)) return false
        if (recoveryGate.awaiting) {
            failedRecoveries++
            FileLogger.log(
                TAG,
                "watchdog recovery: prior restart produced no output, failedRecoveries=$failedRecoveries",
            )
        }
        FileLogger.log(TAG, "watchdog recovery: restarting encoder (keep buffer)")
        // 先开始新一轮恢复计数，再重启编码器：restartEncoder 里创建 codec、挂 surface
        // 之后，新编码器可能立刻回调（静止画面会补推一帧）；若返回后才清零计数，
        // 这一帧会被覆盖，restartProducedNoOutput 仍为 true，保存时误报「画面截止」。
        recoveryGate.begin()
        restartEncoder(keepBuffer = true)
        return true
    }

    /**
     * 重建编码器,复用原 VirtualDisplay(Android 14+ 同一投影实例禁止二次创建)。
     * @param keepBuffer true=看门狗恢复:保留缓冲,由 csd/PTS 守卫兜底;
     *                   false=旋转:尺寸已变,旧缓冲不可复用,无条件清空。
     */
    @Synchronized
    private fun restartEncoder(keepBuffer: Boolean) {
        val vd = virtualDisplay
        if (vd == null) {
            FileLogger.log(TAG, "restart without virtual display, ignored")
            return
        }
        FileLogger.log(TAG, "restartEncoder begin keepBuffer=$keepBuffer")
        encoder?.stop()
        encoder = null
        if (keepBuffer) {
            // 保留缓冲,记下重启前的 csd 供新编码器 onOutputFormat 对比。
            // videoFormat 不清空:若新编码器迟迟无输出,旧缓冲仍可按旧 csd 正常保存。
            keepRestartPrevCsd0 = videoFormat?.csdBytes("csd-0")
            keepRestartPrevCsd1 = videoFormat?.csdBytes("csd-1")
            keepRestartGuardActive = true
            ptsGuardActive = true
        } else {
            videoBuffer.clear()
            videoFormat = null
            lastBufferedVideoPtsUs = Long.MIN_VALUE
        }
        try {
            val enc = createEncoder()
            encoder = enc
            // 换绑到新编码器输入面,不新建 VirtualDisplay
            vd.resize(currentWidth, currentHeight, context.resources.displayMetrics.densityDpi)
            vd.setSurface(enc.inputSurface)
            // 宽限期:重启后短时间内看门狗不应误报
            lastVideoPacketNs = System.nanoTime()
            lastRestartMs = System.currentTimeMillis()
            FaultInjection.onEncoderRestarted()
            FileLogger.log(
                TAG,
                "encoder restarted ${currentWidth}x$currentHeight rotation=$lastRotation keepBuffer=$keepBuffer",
            )
        } catch (t: Throwable) {
            FileLogger.log(TAG, "restart encoder failed", t)
            listener?.onError(t)
            return
        }
        if (!keepBuffer) {
            // 旋转路径才重建悬浮窗;看门狗恢复不影响 UI,也不弹「缓冲已重新开始」
            listener?.onRotationChanged()
        }
    }

    private var currentWidth = 0
    private var currentHeight = 0

    /** 视频编码包统一入口:更新缓冲与 PTS 追踪,并执行保留缓冲重启的 PTS 守卫。 */
    private fun onVideoOutputPacket(packet: EncodedPacket) {
        if (ptsGuardActive) {
            ptsGuardActive = false
            if (WatchdogPolicy.ptsRewound(lastBufferedVideoPtsUs, packet.ptsUs)) {
                FileLogger.log(
                    TAG,
                    "kept-buffer guard: new encoder pts rewound " +
                        "(last=$lastBufferedVideoPtsUs new=${packet.ptsUs}), buffer cleared",
                )
                videoBuffer.clear()
                lastBufferedVideoPtsUs = Long.MIN_VALUE
            }
        }
        // 静止画面时重启只会补推 1 帧定格;达到持续输出阈值才算恢复成功。
        if (recoveryGate.onPacket()) {
            failedRecoveries = 0
        }
        lastBufferedVideoPtsUs = packet.ptsUs
        videoBuffer.onPacket(packet)
        lastBufferedPacketNs = System.nanoTime()
    }

    /** 视频输出格式统一入口:执行保留缓冲重启的 csd 一致性守卫。 */
    private fun onVideoOutputFormat(format: MediaFormat) {
        if (keepRestartGuardActive) {
            keepRestartGuardActive = false
            val newCsd0 = format.csdBytes("csd-0")
            val newCsd1 = format.csdBytes("csd-1")
            if (!WatchdogPolicy.csdCompatible(keepRestartPrevCsd0, keepRestartPrevCsd1, newCsd0, newCsd1)) {
                FileLogger.log(TAG, "kept-buffer guard: csd changed after restart, buffer cleared")
                videoBuffer.clear()
                lastBufferedVideoPtsUs = Long.MIN_VALUE
            }
        }
        videoFormat = format
        listener?.onVideoFormat(format)
    }

    /** 提取 format 中的 csd(缺失或读取失败返回 null)。 */
    private fun MediaFormat.csdBytes(key: String): ByteArray? = try {
        val bb = getByteBuffer(key) ?: return null
        val dup = bb.duplicate()
        val arr = ByteArray(dup.remaining())
        dup.get(arr)
        arr
    } catch (t: Throwable) {
        null
    }

    /** 创建并启动视频编码器(尺寸按当前旋转与编码器能力解析)。 */
    private fun createEncoder(): VideoEncoder {
        val (w, h) = resolveSize()
        currentWidth = w
        currentHeight = h
        val enc = VideoEncoder(
            width = w,
            height = h,
            frameRate = settings.frameRate,
            bitrateBps = settings.videoBitrateBps,
            mime = settings.videoMime,
        )
        enc.listener = object : VideoEncoder.Listener {
            override fun onPacket(packet: EncodedPacket) {
                lastVideoPacketNs = System.nanoTime()
                onVideoOutputPacket(packet)
            }

            override fun onOutputFormat(format: MediaFormat) {
                onVideoOutputFormat(format)
            }

            override fun onError(t: Throwable) {
                Log.e(TAG, "video encoder error", t)
                listener?.onError(t)
            }
        }
        enc.start()
        // 编码器不发周期 IDR 时,缓冲请求强制关键帧
        videoBuffer.onSegmentOverrun = { enc.requestKeyFrame() }
        return enc
    }

    private fun startVideo() {
        val enc = createEncoder()
        encoder = enc
        lastVideoPacketNs = System.nanoTime()
        // 首次启动才创建 VirtualDisplay(同一 MediaProjection 只能建一个)
        virtualDisplay = projection.createVirtualDisplay(
            "highlight-recorder",
            currentWidth, currentHeight,
            context.resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            enc.inputSurface, null, null,
        )
        Log.i(TAG, "video started ${currentWidth}x$currentHeight rotation=$lastRotation")
    }

    private fun startAudio() {
        if (settings.audioSource == AudioSource.MUTE) return
        try {
            val audio = AudioCaptureEncoder(settings.audioSource, projection)
            audio.listener = object : AudioCaptureEncoder.Listener {
                override fun onPacket(packet: EncodedPacket) {
                    audioPacketsEmitted.incrementAndGet()
                    audioBuffer.onPacket(packet)
                }

                override fun onOutputFormat(format: MediaFormat) {
                    audioFormat = format
                }

                override fun onError(t: Throwable) {
                    FileLogger.log(TAG, "audio error, continue without audio: ${t.message}")
                    Log.w(TAG, "audio error, continue without audio", t)
                    effectiveAudioSource = null
                    audioUnavailableReason = "运行中音频出错: ${t.message ?: t.javaClass.simpleName}"
                    listener?.onAudioUnavailable(audioUnavailableReason!!)
                }
            }
            audio.start()
            effectiveAudioSource = audio.effectiveSource
            audioUnavailableReason = null
            audioEncoder = audio
        } catch (t: Throwable) {
            FileLogger.log(TAG, "audio capture unavailable, continue muted: ${t.message}")
            Log.w(TAG, "audio capture unavailable, continue muted", t)
            effectiveAudioSource = null
            audioUnavailableReason = "音频初始化失败: ${t.message ?: t.javaClass.simpleName}"
            listener?.onAudioUnavailable(audioUnavailableReason!!)
        }
    }

    /**
     * 现在保存能得到的画面时长（微秒）：取最近 [windowUs] 的分片快照长度，
     * 没有可保存的帧返回 0。以分片实际范围为准，不按设定值虚报。
     */
    fun savableDurationUs(windowUs: Long): Long {
        val segs = videoBuffer.snapshot(windowUs)
        if (segs.isEmpty()) return 0L
        return (segs.last().endPtsUs - segs.first().startPtsUs).coerceAtLeast(0L)
    }

    fun stop() {
        if (!running) return
        running = false
        runCatching {
            context.getSystemService(DisplayManager::class.java)
                ?.unregisterDisplayListener(displayListener)
        }
        try {
            virtualDisplay?.release()
        } catch (t: Throwable) {
            Log.w(TAG, "release virtual display", t)
        }
        virtualDisplay = null
        encoder?.stop()
        encoder = null
        audioEncoder?.stop()
        audioEncoder = null
        videoBuffer.clear()
        audioBuffer.clear()
        // 重置看门狗恢复状态,下次录制从干净状态开始
        lastBufferedVideoPtsUs = Long.MIN_VALUE
        lastBufferedPacketNs = 0L
        keepRestartGuardActive = false
        ptsGuardActive = false
        recoveryGate.reset()
        failedRecoveries = 0
        FileLogger.log(TAG, "pipeline stopped")
    }

    private fun currentRotation(): Int {
        val dm = context.getSystemService(DisplayManager::class.java)
        @Suppress("DEPRECATION")
        return dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
    }

    /**
     * 按设置与当前方向解析输出分辨率,保持屏幕宽高比,
     * 并收敛到编码器能力范围内(部分芯片长边上限 1920,超限 configure 直接失败)。
     *
     * 注意:Display.getRealSize() 返回的已是**当前方向**的尺寸(系统已随旋转交换),
     * 不能再按 rotation 手动交换——否则横屏会被二次旋转成竖屏尺寸(本 bug 的教训:
     * 双重旋转导致横竖屏算出同一尺寸,旋转检测被误判为"无变化"而跳过编码器重启)。
     */
    private fun resolveSize(): Pair<Int, Int> {
        val dm = context.getSystemService(DisplayManager::class.java)
        val display: Display? = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        val real = android.graphics.Point()
        @Suppress("DEPRECATION")
        display?.getRealSize(real)
        var sw = if (real.x > 0) real.x else context.resources.displayMetrics.widthPixels
        var sh = if (real.y > 0) real.y else context.resources.displayMetrics.heightPixels
        if (sw <= 0 || sh <= 0) {
            sw = 1080; sh = 2400
        }

        val (w, h) = if (settings.resolutionShortEdge <= 0) {
            even(sw) to even(sh)
        } else {
            // 目标短边不超过屏幕实际短边,避免无谓放大(如 4K 档位用于 1080p 屏)
            val target = minOf(settings.resolutionShortEdge, minOf(sw, sh))
            if (sw <= sh) {
                target to (target.toLong() * sh / sw).toInt()
            } else {
                (target.toLong() * sw / sh).toInt() to target
            }.let { even(it.first) to even(it.second) }
        }
        return clampToEncoderCaps(w, h)
    }

    /** 等比缩小到编码器支持的尺寸(含对齐约束);完全不支持时保底 720p。 */
    private fun clampToEncoderCaps(w: Int, h: Int): Pair<Int, Int> {
        val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { ci ->
            ci.isEncoder && ci.supportedTypes.any { it.equals(settings.videoMime, ignoreCase = true) }
        } ?: return w to h
        val caps = runCatching {
            info.getCapabilitiesForType(settings.videoMime).videoCapabilities
        }.getOrNull() ?: return w to h

        val wa = caps.widthAlignment
        val ha = caps.heightAlignment
        var cw = w / wa * wa
        var ch = h / ha * ha
        var guard = 0
        while (!caps.isSizeSupported(cw, ch) && guard++ < 40 && cw > 320 && ch > 320) {
            cw = (cw * 9 / 10) / wa * wa
            ch = (ch * 9 / 10) / ha * ha
        }
        if (!caps.isSizeSupported(cw, ch)) {
            Log.w(TAG, "encoder caps unsupported even after clamp, fallback 1280x720")
            return 1280 to 720
        }
        if (cw != w || ch != h) {
            Log.w(TAG, "size clamped to encoder caps: ${w}x$h -> ${cw}x$ch")
        }
        return cw to ch
    }

    private fun even(v: Int): Int = v - (v % 2)
}

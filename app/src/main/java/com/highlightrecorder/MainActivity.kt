package com.highlightrecorder

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import com.highlightrecorder.data.VideoItem
import com.highlightrecorder.service.RecordingService
import com.highlightrecorder.ui.AboutScreen
import com.highlightrecorder.ui.HomeScreen
import com.highlightrecorder.ui.LibraryScreen
import com.highlightrecorder.ui.MainViewModel
import com.highlightrecorder.ui.OnboardingScreen
import com.highlightrecorder.ui.PairingScreen
import com.highlightrecorder.ui.PlayerScreen
import com.highlightrecorder.ui.SettingsScreen
import com.highlightrecorder.ui.TrashScreen
import com.highlightrecorder.ui.UploadScreen
import com.highlightrecorder.ui.UploadViewModel
import com.highlightrecorder.ui.theme.HighlightRecorderTheme

/** 去绑定页往返时保留的整组选片（只存原片 URI，跨旋转保留）。 */
private val PendingUrisSaver = androidx.compose.runtime.saveable.listSaver<List<String>, String>(
    save = { it },
    restore = { it },
)

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mountContent()
    }

    /**
     * 部分 ROM(HyperOS 等)在外部 Activity(录屏授权弹窗/浏览器/播放器)往返后,
     * ComposeView 可能丢失,整页只剩窗口底色(深色灰屏/浅色白屏)。
     * onResume 时发现内容为空则重新挂载。
     */
    override fun onResume() {
        super.onResume()
        com.highlightrecorder.overlay.OverlayManager.setAppInForeground(true)
        val content = findViewById<android.view.ViewGroup>(android.R.id.content)
        if (content.childCount == 0) {
            com.highlightrecorder.data.FileLogger.log("MainActivity", "content view lost, remounting")
            mountContent()
        }
        // 回到前台时顺带做一次受限鉴权探测:认证暂停的任务只在凭据重新被接受后才恢复
        com.highlightrecorder.upload.UploadCoordinator.onForeground(this)
    }

    override fun onPause() {
        super.onPause()
        // 离开 App（游戏/他人应用）时恢复悬浮球；App 内用首页按钮保存，不遮内容。
        com.highlightrecorder.overlay.OverlayManager.setAppInForeground(false)
    }

    private fun mountContent() {
        setContent {
            HighlightRecorderTheme {
                Surface(color = MaterialTheme.colorScheme.background) {
                    val vm: MainViewModel = viewModel()
                    val uploadVm: UploadViewModel = viewModel()
                    var route by rememberSaveable {
                        mutableStateOf(if (vm.onboarded.value) "home" else "onboarding")
                    }
                    // 片库未绑定 → 绑定页 → 回到原片再次确认（整组选片，保持顺序）
                    var pendingUploadUris by rememberSaveable(stateSaver = PendingUrisSaver) {
                        mutableStateOf<List<String>>(emptyList())
                    }
                    // 应用内播放器状态（进程重建后回到片库，不崩）
                    var playerUri by rememberSaveable { mutableStateOf<String?>(null) }
                    var playerName by rememberSaveable { mutableStateOf("") }
                    var playerDuration by rememberSaveable { mutableStateOf(0L) }
                    var playerSize by rememberSaveable { mutableStateOf(0L) }
                    var playerDateAdded by rememberSaveable { mutableStateOf(0L) }

                    BackHandler(enabled = route != "home" && route != "onboarding") {
                        route = when (route) {
                            "trash" -> "library"
                            "player" -> "library"
                            "pair" -> if (pendingUploadUris.isNotEmpty()) "library" else "home"
                            else -> "home"
                        }
                    }

                    val lifecycleOwner = LocalLifecycleOwner.current
                    DisposableEffect(lifecycleOwner) {
                        val observer = LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_RESUME) vm.refreshPermissions()
                        }
                        lifecycleOwner.lifecycle.addObserver(observer)
                        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                    }

                    // MediaProjection 系统同意弹窗(每次开始录制都需确认,Android 14+ 强制)。
                    // 取消/返回 resultCode != OK → 不启动采集。
                    val projectionLauncher = rememberLauncherForActivityResult(
                        ActivityResultContracts.StartActivityForResult(),
                    ) { result ->
                        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                            ContextCompat.startForegroundService(
                                this,
                                RecordingService.startIntent(
                                    this, result.resultCode, result.data!!,
                                ),
                            )
                        }
                    }
                    val requestProjection = {
                        val mpm = getSystemService(MediaProjectionManager::class.java)
                        val intent = if (Build.VERSION.SDK_INT >= 34) {
                            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                        } else {
                            @Suppress("DEPRECATION")
                            mpm.createScreenCaptureIntent()
                        }
                        projectionLauncher.launch(intent)
                    }

                    val openPlayer: (VideoItem) -> Unit = { item ->
                        playerUri = item.uri.toString()
                        playerName = item.name
                        playerDuration = item.durationMs
                        playerSize = item.sizeBytes
                        playerDateAdded = item.dateAddedSec
                        route = "player"
                    }

                    when (route) {
                        "onboarding" -> OnboardingScreen(
                            viewModel = vm,
                            uploadViewModel = uploadVm,
                            onFinished = { route = "home" },
                        )

                        "settings" -> SettingsScreen(
                            viewModel = vm,
                            uploadViewModel = uploadVm,
                            onBack = { route = "home" },
                            onGoBinding = {
                                pendingUploadUris = emptyList()
                                route = "pair"
                            },
                            onGoAbout = { route = "about" },
                        )

                        "library" -> LibraryScreen(
                            uploadViewModel = uploadVm,
                            onBack = { route = "home" },
                            onGoTrash = { route = "trash" },
                            onSettings = { route = "settings" },
                            onUploads = { route = "uploads" },
                            onPlay = openPlayer,
                            // 整组选片一起去绑定页；回来时按同一顺序带回
                            onGoBinding = { items ->
                                pendingUploadUris = items.map { it.uri.toString() }
                                route = "pair"
                            },
                            initialUploadUris = pendingUploadUris.takeIf { it.isNotEmpty() },
                            onInitialConsumed = { pendingUploadUris = emptyList() },
                        )

                        "trash" -> TrashScreen(onBack = { route = "library" })

                        "uploads" -> UploadScreen(
                            viewModel = uploadVm,
                            onBack = { route = "home" },
                        )

                        "pair" -> PairingScreen(
                            uploadViewModel = uploadVm,
                            pendingClip = pendingUploadUris.isNotEmpty(),
                            onBack = { route = if (pendingUploadUris.isNotEmpty()) "library" else "home" },
                            onReturnToClip = { route = "library" },
                        )

                        "player" -> {
                            val uri = playerUri ?: run { route = "library"; ""
                            }
                            if (uri.isNotEmpty()) {
                                val item = VideoItem(
                                    id = uri.hashCode().toLong(),
                                    uri = Uri.parse(uri),
                                    name = playerName,
                                    durationMs = playerDuration,
                                    sizeBytes = playerSize,
                                    dateAddedSec = playerDateAdded,
                                )
                                PlayerScreen(
                                    item = item,
                                    onBack = { route = "library" },
                                    onUpload = {
                                        pendingUploadUris = listOf(uri)
                                        route = "library"
                                    },
                                    onExternal = {
                                        val intent = Intent(Intent.ACTION_VIEW).apply {
                                            setDataAndType(item.uri, "video/mp4")
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        runCatching { startActivity(intent) }
                                    },
                                )
                            }
                        }

                        "about" -> AboutScreen(onBack = { route = "settings" })

                        else -> HomeScreen(
                            viewModel = vm,
                            uploadViewModel = uploadVm,
                            onRequestStartRecording = requestProjection,
                            onGoOnboarding = { route = "onboarding" },
                            onGoBinding = {
                                pendingUploadUris = emptyList()
                                route = "pair"
                            },
                            onGoSettings = { route = "settings" },
                            onGoLibrary = { route = "library" },
                            onGoUploads = { route = "uploads" },
                            onPlay = openPlayer,
                        )
                    }
                }
            }
        }
    }
}

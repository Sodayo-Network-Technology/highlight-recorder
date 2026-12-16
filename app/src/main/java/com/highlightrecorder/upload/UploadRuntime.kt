package com.highlightrecorder.upload

import android.content.Context
import android.net.Uri
import com.highlightrecorder.data.FileLogger
import com.highlightrecorder.upload.protocol.CloudreveV4Uploader
import com.highlightrecorder.upload.protocol.ListResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

/**
 * 编排层用到的协议操作。[CloudreveV4Uploader] 的薄适配;测试用合成实现记录
 * 「实际发起了几次上传、几次列表请求」,用来区分受限鉴权探测与实际上传。
 */
interface UploadClient {
    suspend fun upload(
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        sha256: String?,
        clientUploadId: String,
        targetFolder: String,
        source: ChunkSource,
        lastModifiedMs: Long?,
        onProgress: suspend (bytes: Long, parts: Int, totalParts: Int) -> Unit,
    ): String?

    suspend fun listFiles(folderUri: String, pageSize: Int): ListResult

    suspend fun resolveFileId(folderUri: String, fileName: String): String?
}

class CloudreveUploadClient(baseUrl: HttpUrl, credentials: CredentialProvider) : UploadClient {

    private val delegate = CloudreveV4Uploader(baseUrl, credentials)

    override suspend fun upload(
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        sha256: String?,
        clientUploadId: String,
        targetFolder: String,
        source: ChunkSource,
        lastModifiedMs: Long?,
        onProgress: suspend (bytes: Long, parts: Int, totalParts: Int) -> Unit,
    ): String? = delegate.upload(
        fileName = fileName,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        sha256 = sha256,
        clientUploadId = clientUploadId,
        targetFolder = targetFolder,
        source = source,
        lastModifiedMs = lastModifiedMs,
        onProgress = onProgress,
    )

    override suspend fun listFiles(folderUri: String, pageSize: Int): ListResult =
        delegate.listFiles(folderUri, pageSize)

    override suspend fun resolveFileId(folderUri: String, fileName: String): String? =
        delegate.resolveFileId(folderUri, fileName)
}

/** 任务调度出口(生产=WorkManager 唯一队列)。编排层只依赖本接口,测试可统计排队次数。 */
interface UploadSchedulerPort {
    fun enqueue(clientUploadId: String, wifiOnly: Boolean)

    /** 任务进入认证暂停后安排一次受限探测(网络恢复时执行)。默认不安排。 */
    fun scheduleAuthProbe(wifiOnly: Boolean) {}
}

/**
 * 上传编排(执行单个任务、重排队列、片库手动上传)所需的全部外部能力。
 * 生产实现见 [AndroidUploadRuntime];JVM 测试用合成实现驱动**同一段编排代码**。
 */
interface UploadRuntime {
    val repo: UploadTaskRepository
    val scheduler: UploadSchedulerPort

    suspend fun settings(): UploadSettings

    /** 当前配对快照(未配对/旧配对缺身份 = null)。 */
    fun binding(): PairedUploadSnapshot?

    /** 凭据存储里记录的设备 id(未配对为 -1)。只用于未配对时派生任务 id。 */
    fun deviceId(): Long

    fun hasCredentialRecord(): Boolean

    val isDebugBuild: Boolean

    fun now(): Long

    fun client(base: HttpUrl, credentials: CredentialProvider): UploadClient

    fun openSource(contentUri: String, sizeBytes: Long): ChunkSource

    /**
     * 删除一条已上传成功的本机原件,返回实际删除的行数(0 = 没有删到任何文件,例如已不在本机)。
     * 删除失败直接抛出;调用方据此如实记录,不按开关推断结果。
     */
    fun deleteOriginal(contentUri: String): Int

    fun log(message: String, error: Throwable? = null)
}

/** 生产环境:接到进程级单例 [Deps]、WorkManager 与 MediaStore。 */
class AndroidUploadRuntime(context: Context, private val deps: Dep) : UploadRuntime, ManualRuntime {

    private val app = context.applicationContext

    override val repo: UploadTaskRepository get() = deps.repo

    /** 入队临界区与上传执行共用同一把锁。 */
    override val enqueueLock: Mutex get() = deps.uploadMutex

    override val scheduler: UploadSchedulerPort = object : UploadSchedulerPort {
        override fun enqueue(clientUploadId: String, wifiOnly: Boolean) {
            UploadScheduler.enqueue(app, clientUploadId, wifiOnly)
        }

        override fun scheduleAuthProbe(wifiOnly: Boolean) {
            UploadScheduler.enqueueAuthProbe(app, wifiOnly)
        }
    }

    override suspend fun settings(): UploadSettings = deps.settingsRepo.snapshot()

    override fun binding(): PairedUploadSnapshot? = deps.tokenStore.uploadSnapshot()

    override fun deviceId(): Long = deps.tokenStore.deviceId()

    override fun hasCredentialRecord(): Boolean = deps.tokenStore.hasCredentialRecord()

    override val isDebugBuild: Boolean get() = com.highlightrecorder.BuildConfig.DEBUG

    override fun now(): Long = System.currentTimeMillis()

    override fun client(base: HttpUrl, credentials: CredentialProvider): UploadClient =
        CloudreveUploadClient(base, credentials)

    override fun openSource(contentUri: String, sizeBytes: Long): ChunkSource =
        ClipChunkSource(app.contentResolver, Uri.parse(contentUri), sizeBytes)

    override suspend fun sha256Of(contentUri: String, sizeBytes: Long): String? = withContext(Dispatchers.IO) {
        runCatching {
            sha256Of(ClipChunkSource(app.contentResolver, Uri.parse(contentUri), sizeBytes), sizeBytes)
        }.getOrNull()
    }

    /** MediaStore 删除:返回受影响的行数,权限或 I/O 问题按异常抛出。 */
    override fun deleteOriginal(contentUri: String): Int =
        app.contentResolver.delete(Uri.parse(contentUri), null, null)

    override fun log(message: String, error: Throwable?) {
        FileLogger.log(TAG, message, error)
    }

    private companion object {
        const val TAG = "UploadRuntime"
    }
}

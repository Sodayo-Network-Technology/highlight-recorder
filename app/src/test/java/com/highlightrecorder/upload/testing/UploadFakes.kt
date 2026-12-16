package com.highlightrecorder.upload.testing

import com.highlightrecorder.upload.ChunkSource
import com.highlightrecorder.upload.CredentialProvider
import com.highlightrecorder.upload.ManualRuntime
import com.highlightrecorder.upload.PairedUploadSnapshot
import com.highlightrecorder.upload.RetryDisposition
import com.highlightrecorder.upload.UploadClient
import com.highlightrecorder.upload.UploadException
import com.highlightrecorder.upload.UploadSchedulerPort
import com.highlightrecorder.upload.UploadSettings
import com.highlightrecorder.upload.UploadRuntime
import com.highlightrecorder.upload.UploadTarget
import com.highlightrecorder.upload.UploadTaskRepository
import com.highlightrecorder.upload.sha256Of as sha256OfSource
import com.highlightrecorder.upload.db.UploadTaskDao
import com.highlightrecorder.upload.db.UploadTaskEntity
import com.highlightrecorder.upload.protocol.ListResult
import com.highlightrecorder.upload.protocol.RemoteFile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

/**
 * 合成测试替身(JVM,无 Android)。
 *
 * 仓库是**真实的** [UploadTaskRepository],接在内存 DAO 上——DAO 的每个方法都按 Room
 * 注解的语义实现(IGNORE 插入不覆盖、主键更新、CAS 改投),所以被测的是真实的入库与
 * 状态迁移代码。调度器、协议客户端、配对绑定、时钟是可编程替身,用来统计
 * 「排队了几次、发起了几次上传、发起了几次列表请求」。
 */

class InMemoryUploadTaskDao : UploadTaskDao {

    val rows = LinkedHashMap<String, UploadTaskEntity>()
    var insertCalls = 0
    private val state = MutableStateFlow<List<UploadTaskEntity>>(emptyList())

    private fun publish() {
        state.value = rows.values.toList()
    }

    fun put(task: UploadTaskEntity) {
        rows[task.clientUploadId] = task
        publish()
    }

    override suspend fun insert(task: UploadTaskEntity): Long {
        insertCalls++
        // OnConflictStrategy.IGNORE:主键已存在则不插入、不改动既有行
        if (rows.containsKey(task.clientUploadId)) return -1L
        rows[task.clientUploadId] = task
        publish()
        return rows.size.toLong()
    }

    override suspend fun update(task: UploadTaskEntity) {
        if (!rows.containsKey(task.clientUploadId)) return
        rows[task.clientUploadId] = task
        publish()
    }

    override suspend fun byId(id: String): UploadTaskEntity? = rows[id]

    override suspend fun listBySha(sha256: String): List<UploadTaskEntity> =
        rows.values.filter { it.sha256 == sha256 }.sortedByDescending { it.createdAt }

    override suspend fun pending(): List<UploadTaskEntity> =
        rows.values
            .filter { it.state == UploadTaskEntity.STATE_QUEUED || it.state == UploadTaskEntity.STATE_RETRY_WAIT }
            .sortedBy { it.createdAt }

    override suspend fun byStates(states: List<String>): List<UploadTaskEntity> =
        rows.values.filter { it.state in states }.sortedBy { it.createdAt }

    override fun observeAll(): Flow<List<UploadTaskEntity>> = state

    override suspend fun listByContentUri(uri: String): List<UploadTaskEntity> =
        rows.values.filter { it.contentUri == uri }

    override suspend fun resetForRetry(id: String) {
        val row = rows[id] ?: return
        rows[id] = row.copy(
            state = UploadTaskEntity.STATE_QUEUED,
            uploadedBytes = 0,
            uploadedParts = 0,
            lastError = null,
            nextRetryAt = null,
            hold = null,
        )
        publish()
    }

    override suspend fun resetStuck() {
        rows.keys.toList().forEach { id ->
            val row = rows[id] ?: return@forEach
            if (row.state == UploadTaskEntity.STATE_UPLOADING) rows[id] = row.copy(state = UploadTaskEntity.STATE_QUEUED)
        }
        publish()
    }

    override suspend fun retarget(id: String, base: String, targetId: String, label: String?, now: Long): Int {
        val row = rows[id] ?: return 0
        if (row.state == UploadTaskEntity.STATE_UPLOADING || row.state == UploadTaskEntity.STATE_DONE) return 0
        rows[id] = row.copy(
            targetBase = base,
            targetId = targetId,
            targetLabel = label,
            state = UploadTaskEntity.STATE_QUEUED,
            retryCount = 0,
            nextRetryAt = null,
            lastError = null,
            hold = null,
            uploadedBytes = 0,
            uploadedParts = 0,
            updatedAt = now,
        )
        publish()
        return 1
    }

    override suspend fun delete(id: String) {
        rows.remove(id)
        publish()
    }
}

class RecordingScheduler : UploadSchedulerPort {
    /** 每次入队一条记录(不去重):用来断言「排了几次队」。 */
    val enqueued = ArrayList<Pair<String, Boolean>>()
    var authProbeScheduled = 0

    override fun enqueue(clientUploadId: String, wifiOnly: Boolean) {
        enqueued += clientUploadId to wifiOnly
    }

    override fun scheduleAuthProbe(wifiOnly: Boolean) {
        authProbeScheduled++
    }

    fun count(id: String): Int = enqueued.count { it.first == id }
}

/** 记录每一次上传与列表请求;行为可编程。 */
class FakeUploadClient : UploadClient {

    class UploadCall(
        val fileName: String,
        val sha256: String?,
        val clientUploadId: String,
        val targetFolder: String,
        val lastModifiedMs: Long?,
        val bytes: ByteArray,
        val token: String,
    )

    val uploads = ArrayList<UploadCall>()
    val lists = ArrayList<Pair<String, Int>>()
    val resolved = ArrayList<String>()

    /** 返回 file id;抛出 [UploadException] 模拟失败。 */
    var onUpload: suspend (UploadCall) -> String? = { "file-" + it.fileName }
    var onList: suspend (folder: String, pageSize: Int) -> ListResult = { _, pageSize -> ListResult(emptyList(), pageSize) }
    var onResolve: suspend (folder: String, fileName: String) -> String? = { _, name -> "file-$name" }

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
    ): String? {
        val buffer = java.io.ByteArrayOutputStream()
        source.open(0L, sizeBytes.toInt()).use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                buffer.write(buf, 0, n)
            }
        }
        val call = UploadCall(fileName, sha256, clientUploadId, targetFolder, lastModifiedMs, buffer.toByteArray(), "")
        uploads += call
        onProgress(sizeBytes, 1, 1)
        return onUpload(call)
    }

    override suspend fun listFiles(folderUri: String, pageSize: Int): ListResult {
        lists += folderUri to pageSize
        return onList(folderUri, pageSize)
    }

    override suspend fun resolveFileId(folderUri: String, fileName: String): String? {
        resolved += fileName
        return onResolve(folderUri, fileName)
    }
}

class FakeUploadRuntime(
    val dao: InMemoryUploadTaskDao = InMemoryUploadTaskDao(),
) : UploadRuntime, ManualRuntime {

    override val repo = UploadTaskRepository(dao)
    override val scheduler = RecordingScheduler()
    val client = FakeUploadClient()

    var settingsState = UploadSettings(enabled = true, serverUrl = SITE, token = "")
    var bindingState: PairedUploadSnapshot? = null
    var credentialRecord = false
    var debugBuild = false
    var clock = 1_800_000_000_000L
    var device = 7L

    /** contentUri -> 原片字节 */
    val files = LinkedHashMap<String, ByteArray>()

    /** 每次 deleteOriginal 调用记一条(不论是否真的删到),用来断言「调用了几次删除」。 */
    val deleted = ArrayList<String>()
    val logs = ArrayList<String>()
    var shaCalls = 0
    var shaDelayMs = 0L

    /** 设置读取次数(含执行开始那一次)。 */
    var settingsCalls = 0

    /**
     * 测试接缝:第 n 次读取设置时的行为;返回 null 表示照常返回 [settingsState]。
     * 可在上传结束后的那次读取上改掉 [settingsState](模拟用户上传中关掉开关)、抛异常(读取失败/取消)。
     */
    var onSettingsCall: (suspend (call: Int) -> UploadSettings?)? = null

    /**
     * 测试接缝:删除原片的行为;默认真的把它从 [files] 移走并返回 1。
     * 返回 0 或抛异常用来模拟「没删到」。
     */
    var onDeleteOriginal: (String) -> Int = { uri -> if (files.remove(uri) != null) 1 else 0 }

    override val enqueueLock = Mutex()

    fun pair(target: UploadTarget = TARGET_A, deviceId: Long = device): PairedUploadSnapshot {
        device = deviceId
        val snapshot = PairedUploadSnapshot(target, INGEST_URI, "token-$deviceId", deviceId)
        bindingState = snapshot
        credentialRecord = true
        return snapshot
    }

    fun unpair(clearRecord: Boolean = true) {
        bindingState = null
        if (clearRecord) credentialRecord = false
    }

    fun putClip(uri: String, bytes: ByteArray): String {
        files[uri] = bytes
        return uri
    }

    override suspend fun settings(): UploadSettings {
        settingsCalls++
        return onSettingsCall?.invoke(settingsCalls) ?: settingsState
    }

    override fun binding(): PairedUploadSnapshot? = bindingState

    override fun deviceId(): Long = device

    override fun hasCredentialRecord(): Boolean = credentialRecord

    override val isDebugBuild: Boolean get() = debugBuild

    override fun now(): Long = clock

    override fun client(base: HttpUrl, credentials: CredentialProvider): UploadClient = client

    override fun openSource(contentUri: String, sizeBytes: Long): ChunkSource =
        BytesSource(files[contentUri] ?: throw IOException("missing: $contentUri"))

    override suspend fun sha256Of(contentUri: String, sizeBytes: Long): String? {
        shaCalls++
        if (shaDelayMs > 0) kotlinx.coroutines.delay(shaDelayMs)
        val bytes = files[contentUri] ?: return null
        return sha256OfSource(BytesSource(bytes), bytes.size.toLong())
    }

    override fun deleteOriginal(contentUri: String): Int {
        deleted += contentUri
        return onDeleteOriginal(contentUri)
    }

    override fun log(message: String, error: Throwable?) {
        logs += message + (error?.let { " | ${it.message}" } ?: "")
    }

    companion object {
        const val SITE = "https://drive.example.com"
        const val OTHER_SITE = "https://other.example.net"
        const val INGEST_URI = "cloudreve://evidence/mobile"
        val TARGET_A = UploadTarget(SITE, "v1:" + "a".repeat(64), "岗位A")
        val TARGET_B = UploadTarget(SITE, "v1:" + "b".repeat(64), "岗位B")
        val TARGET_C = UploadTarget(SITE, "v1:" + "c".repeat(64), "岗位C")
        /** 与 A 同 id、不同站点。 */
        val TARGET_A_OTHER_SITE = UploadTarget(OTHER_SITE, "v1:" + "a".repeat(64), "岗位A")

        fun url(raw: String): HttpUrl = raw.toHttpUrlOrNull() ?: error("bad url $raw")

        fun authRejected(): UploadException =
            UploadException(httpCode = 401, disposition = RetryDisposition.AUTH_SUSPECT, message = "device token invalid (test)")

        fun networkDown(): UploadException =
            UploadException(httpCode = null, disposition = RetryDisposition.RETRY, message = "connect timeout (test)")

        fun permanent(): UploadException =
            UploadException(httpCode = 403, disposition = RetryDisposition.PERMANENT, message = "forbidden (test)")

        fun weakConfirm(): UploadException =
            UploadException(httpCode = null, disposition = RetryDisposition.WEAK_CONFIRM, message = "name conflict (test)", businessCode = 40004)

        fun remote(name: String, size: Long, id: String = "file-$name"): RemoteFile = RemoteFile(id = id, name = name, sizeBytes = size)
    }
}

private class BytesSource(private val bytes: ByteArray) : ChunkSource {
    override fun open(offset: Long, length: Int): InputStream {
        val start = offset.toInt()
        val end = minOf(bytes.size, start + length)
        return ByteArrayInputStream(bytes, start, (end - start).coerceAtLeast(0))
    }
}

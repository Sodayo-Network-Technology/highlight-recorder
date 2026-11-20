package com.highlightrecorder.upload.protocol

import com.highlightrecorder.upload.ChunkSource
import com.highlightrecorder.upload.CredentialProvider
import com.highlightrecorder.upload.ErrorPolicy
import com.highlightrecorder.upload.ErrorPolicy.Phase
import com.highlightrecorder.upload.RetryDisposition
import com.highlightrecorder.upload.UploadException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.ceil

/**
 * Cloudreve V4 原生上传协议客户端:创建会话 → 按存储策略分片 → (对象存储)显式完成。
 *
 * 纯 JVM 实现(不含 Android 依赖),配合 MockWebServer 可完整单测。
 * 响应字段宽容解析(多种拼写兼容),服务端业务码≠0 视为永久失败并携带原始 msg。
 */
class CloudreveV4Uploader(
    baseUrl: HttpUrl,
    private val credentials: CredentialProvider,
    client: OkHttpClient? = null,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {

    constructor(baseUrl: String, credentials: CredentialProvider, client: OkHttpClient? = null) :
        this(baseUrl.toHttpUrlOrNull() ?: throw IllegalArgumentException("baseUrl 无效: $baseUrl"), credentials, client)

    private val base = baseUrl
    private val http = (client ?: OkHttpClient()).newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.MINUTES)
        .writeTimeout(5, TimeUnit.MINUTES)
        .build()

    /**
     * 执行完整上传,返回能从最后一步响应解析到的 file_id(解析不到为 null,
     * file_id 的确切返回时机/字段 TO_VERIFY,见 Drive 侧回复 §2-#5)。
     */
    suspend fun upload(
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        sha256: String?,
        clientUploadId: String,
        targetFolder: String,
        source: ChunkSource,
        policyId: String? = null,
        lastModifiedMs: Long? = null,
        onProgress: suspend (bytes: Long, parts: Int, totalParts: Int) -> Unit = { _, _, _ -> },
    ): String? {
        require(sizeBytes > 0) { "空文件不可上传" }
        val folder = targetFolder.trim().trimEnd('/')
        val session = createSessionWithFallback(
            folder, fileName, sizeBytes, mimeType, sha256, clientUploadId, policyId, lastModifiedMs,
        )

        val plan = planFor(session)
        val totalParts = totalParts(session.chunkSize, sizeBytes)
        var uploaded = 0L
        var lastData: JsonElement? = null
        for (index in 0 until totalParts) {
            val offset = index * session.chunkSize
            val length = minOf(session.chunkSize, sizeBytes - offset).toInt()
            lastData = when (plan) {
                is ChunkPlan.RelayApi -> postChunk(
                    url(CloudreveEndpoints.uploadChunk(plan.sessionId, index)),
                    source, offset, length,
                    // 设备 Token 模式会话无 credential:回退到调用方凭据(交接单 §1.2)
                    headers = plan.credential?.let { mapOf("Authorization" to "Bearer $it") }
                        ?: credentials.authHeaders(),
                )
                is ChunkPlan.RelayUrl -> putChunk(
                    url(withChunkQuery(plan.urls, index)),
                    source, offset, length,
                    headers = mapOf("Authorization" to "Bearer ${plan.credential}"),
                )
                is ChunkPlan.Presigned -> putChunk(
                    url(presignedUrl(plan.urls, index)),
                    source, offset, length, headers = emptyMap(),
                )
            }
            uploaded += length
            onProgress(uploaded, index + 1, totalParts)
        }
        if (needsExplicitComplete(session)) {
            lastData = completeS3(session.sessionId)
        }
        return extractFileId(lastData)
    }

    // ---- 三步协议 ----

    /** 建会话;目标目录 404 时先补救目录,仍失败则回退根目录重试一次。 */
    /** 建会话;目录不存在(HTTP 404 或业务码 404)时先补救目录,仍失败则回退根目录重试一次。
     *  交接 §B.4:配对时服务端已自动建「移动端取证」,此路径仅覆盖用户事后删目录的边缘情况。 */
    private suspend fun createSessionWithFallback(
        folder: String,
        fileName: String,
        sizeBytes: Long,
        mimeType: String,
        sha256: String?,
        clientUploadId: String,
        policyId: String?,
        lastModifiedMs: Long?,
    ): UploadSession {
        fun isNotFound(e: UploadException) = e.httpCode == 404 || e.businessCode == 404
        return try {
            createSession(folder, fileName, sizeBytes, mimeType, sha256, clientUploadId, policyId, lastModifiedMs)
        } catch (e: UploadException) {
            if (isNotFound(e)) {
                // UX-PATCH-02（GPT-6 #7038116287）：只有 ObjectExisted(40004，
                // 目录可能由另一个合法请求先创建) 能按原目标继续重试；
                // 其他错误（权限/网络/限流）必须传播，不能吞掉。
                try {
                    createDirectory(folder)
                } catch (createError: UploadException) {
                    if (createError.businessCode != 40004) throw createError
                }
                try {
                    createSession(folder, fileName, sizeBytes, mimeType, sha256, clientUploadId, policyId, lastModifiedMs)
                } catch (e2: UploadException) {
                    // UX-PATCH-02：移除「回退根目录」兜底——Sodayo 设备授权/
                    // 已选证据落点必须禁止无提示跳至根目录（上传到错误位置=
                    // 文件丢失语义），只能原目标失败并进入持久队列重试。
                    throw e2
                }
            } else {
                throw e
            }
        }
    }

    private suspend fun createSession(
        folder: String,
        fileName: String,
        sizeBytes: Long,
        mimeType: String,
        sha256: String?,
        clientUploadId: String,
        policyId: String?,
        lastModifiedMs: Long?,
    ): UploadSession {
        val uri = if (folder.isEmpty()) "/$fileName" else "$folder/$fileName"
        val body = buildString {
            append('{')
            append("\"uri\":${jsonString(uri)},")
            append("\"size\":$sizeBytes,")
            append("\"name\":${jsonString(fileName)},")
            append("\"mime_type\":${jsonString(mimeType)},")
            // 契约 §4.1:last_modified 为 Unix 毫秒(REV6 勘误:13 位)
            if (lastModifiedMs != null) append("\"last_modified\":$lastModifiedMs,")
            if (policyId != null) append("\"policy_id\":${jsonString(policyId)},")
            if (sha256 != null) append("\"sha256\":${jsonString(sha256)},")
            // 扩展字段:为将来 Sodayo Ingest Adapter 的幂等/来源语义预留,服务端可忽略
            append("\"client_upload_id\":${jsonString(clientUploadId)},")
            append("\"source\":\"android_replay\"}")
        }
        val request = Request.Builder()
            .url(url(CloudreveEndpoints.CREATE_SESSION))
            .header("X-Client-Upload-Id", clientUploadId)
            .put(body.toRequestBody(JSON_MEDIA_TYPE))   // 契约:创建会话为 PUT(交接单 §1.2)
            .build()
        val (_, text) = send(request, Phase.CREATE)
        return parseSession(envelopeData(text, Phase.CREATE))
    }

    /**
     * 目录列表:返回取证目录下的文件(id = hash_id,供 OA 关联)。
     * 显式携带 page_size(交接 §C.3:默认仅 ~100 条,弱确认必须放大);
     * 结果数达到 [pageSize] 时视为可能截断,由调用方按「确认不充分」处理。
     */
    suspend fun listFiles(folderUri: String, pageSize: Int = WEAK_CONFIRM_PAGE_SIZE): ListResult {
        val encoded = java.net.URLEncoder.encode(folderUri, "UTF-8")
        val request = Request.Builder()
            .url(url("${CloudreveEndpoints.LIST_FILES}?uri=$encoded&page_size=$pageSize"))
            .get()
            .build()
        val (_, text) = send(request, Phase.LIST)
        val data = envelopeData(text, Phase.LIST)
        val arr = (data as? JsonObject)?.get("files") as? JsonArray ?: return ListResult(emptyList(), pageSize)
        val files = arr.mapNotNull { el ->
            val f = el as? JsonObject ?: return@mapNotNull null
            val id = f.string("id", "file_id", "hash_id") ?: return@mapNotNull null
            RemoteFile(
                id = id,
                name = f.string("name", "file_name") ?: "",
                sizeBytes = f.long("size", "size_bytes"),
            )
        }
        return ListResult(files, pageSize)
    }

    /** 按文件名解析 hash_id;列表偶发滞后时短暂重试,仍找不到返回 null。 */
    suspend fun resolveFileId(
        folderUri: String,
        fileName: String,
        attempts: Int = 2,
        retryDelayMs: Long = 2000,
    ): String? {
        repeat(attempts) { attempt ->
            runCatching { listFiles(folderUri) }.getOrNull()
                ?.files?.firstOrNull { it.name == fileName }
                ?.let { return it.id }
            if (attempt < attempts - 1) kotlinx.coroutines.delay(retryDelayMs)
        }
        return null
    }

    /** Cloudreve 自身分片 API:契约方法为 POST(交接单 §1.2)。 */
    private suspend fun postChunk(
        url: HttpUrl,
        source: ChunkSource,
        offset: Long,
        length: Int,
        headers: Map<String, String>,
    ): JsonElement? {
        val request = Request.Builder()
            .url(url)
            .post(chunkBody(source, offset, length))
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        val (_, text) = send(request, Phase.CHUNK, useCredentialHeaders = false)
        return envelopeData(text, Phase.CHUNK)
    }

    private suspend fun putChunk(
        url: HttpUrl,
        source: ChunkSource,
        offset: Long,
        length: Int,
        headers: Map<String, String>,
    ): JsonElement? {
        val request = Request.Builder()
            .url(url)
            .put(chunkBody(source, offset, length))
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        val (_, text) = send(request, Phase.CHUNK, useCredentialHeaders = false)
        return envelopeData(text, Phase.CHUNK)
    }

    private suspend fun completeS3(sessionId: String): JsonElement? {
        val request = Request.Builder()
            .url(url(CloudreveEndpoints.completeS3(sessionId)))
            .post("{}".toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val (_, text) = send(request, Phase.COMPLETE)
        return envelopeData(text, Phase.COMPLETE)
    }

    private suspend fun createDirectory(folder: String) {
        // UX-PATCH-02（GPT-6 #7038116287）：服务端 /file/create 的 Type 必填且
        // 仅 file|folder（service/explorer/file.go）——body 必须携带 type；
        // 响应 envelope 经 envelopeData 校验（业务码非 0 抛 UploadException，
        // 不再静默吞掉目录创建失败）。
        val body = """{"uri":${jsonString(folder)},"type":"folder"}"""
        val request = Request.Builder()
            .url(url(CloudreveEndpoints.CREATE_DIRECTORY))
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val (_, text) = send(request, Phase.CREATE)
        envelopeData(text, Phase.CREATE)
    }

    // ---- 请求执行与响应解析 ----

    private suspend fun send(
        request: Request,
        phase: Phase,
        useCredentialHeaders: Boolean = true,
    ): Pair<Int, String> {
        val signed = request.newBuilder().apply {
            if (useCredentialHeaders) credentials.authHeaders().forEach { (k, v) -> header(k, v) }
        }.build()
        http.newCall(signed).await().use { resp ->
            // body 只读一次;非 2xx 也可能携带 JSON envelope 业务码(设备端点拒绝路径实测形态)
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val env = parseEnvelope(text)
                val business = env?.code?.takeIf { it != 0 }
                throw UploadException(
                    httpCode = resp.code,
                    disposition = if (business != null) {
                        ErrorPolicy.dispositionForBusiness(business)
                    } else {
                        ErrorPolicy.dispositionFor(resp.code, phase)
                    },
                    message = buildString {
                        append("HTTP ${resp.code} [$phase]")
                        if (business != null) append(" code=$business")
                        env?.msg?.takeIf { it.isNotBlank() }?.let { append(": $it") }
                        env?.correlationId?.let { append(" (correlation_id=$it)") }
                    },
                    retryAfterSeconds = if (resp.code == 429) resp.header("Retry-After")?.toLongOrNull() else null,
                    businessCode = business,
                    correlationId = env?.correlationId,
                )
            }
            return resp.code to text
        }
    }

    /** Cloudreve 统一响应包裹 {code,data,msg,correlation_id}:业务码≠0 按契约 §7 分流。 */
    private fun envelopeData(text: String, phase: Phase): JsonElement? {
        val env = parseEnvelope(text)
            ?: throw UploadException(null, RetryDisposition.PERMANENT, "[$phase] 响应不是合法 JSON")
        val code = env.code ?: 0
        if (code != 0) {
            throw UploadException(
                httpCode = null,
                disposition = ErrorPolicy.dispositionForBusiness(code),
                message = buildString {
                    append("服务端业务码 $code [$phase]: ${env.msg ?: "未知错误"}")
                    env.correlationId?.let { append(" (correlation_id=$it)") }
                },
                businessCode = code,
                correlationId = env.correlationId,
            )
        }
        return env.data
    }

    private class Envelope(val code: Int?, val msg: String?, val data: JsonElement?, val correlationId: String?)

    private fun parseEnvelope(text: String): Envelope? {
        val root = runCatching { json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return null
        return Envelope(
            code = (root["code"] as? JsonPrimitive)?.intOrNull,
            msg = (root["msg"] as? JsonPrimitive)?.contentOrNull,
            data = root["data"],
            correlationId = (root["correlation_id"] as? JsonPrimitive)?.contentOrNull,
        )
    }

    private fun parseSession(data: JsonElement?): UploadSession {
        val obj = (data as? JsonObject)?.let { d -> (d["upload_session"] as? JsonObject) ?: d }
            ?: throw UploadException(null, RetryDisposition.PERMANENT, "创建会话响应缺少 data")
        val sessionId = obj.string("session_id", "sessionId", "id")
            ?: throw UploadException(null, RetryDisposition.PERMANENT, "会话响应缺少 session_id")
        val policy = obj["storage_policy"] as? JsonObject
        return UploadSession(
            sessionId = sessionId,
            chunkSize = obj.long("chunk_size", "chunkSize") ?: DEFAULT_CHUNK_SIZE,
            uploadUrls = (obj["upload_urls"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?: emptyList(),
            credential = obj.string("credential", "credentials"),
            policyType = policy?.string("policy_type", "policyType", "type"),
            relay = policy?.string("relay")?.toBooleanStrictOrNull(),
        )
    }

    private fun extractFileId(data: JsonElement?): String? {
        val obj = data as? JsonObject ?: return null
        (obj["file"] as? JsonObject)?.let { f ->
            f.string("id", "file_id")?.let { return it }
        }
        return obj.string("file_id", "fileId", "id")
    }

    // ---- 工具 ----

    private fun url(path: String): HttpUrl =
        base.resolve(path) ?: throw UploadException(null, RetryDisposition.PERMANENT, "非法端点: $path")

    /** 从机中转:分片 URL 追加 ?chunk=序号(兼容 URL 已带 query 的情况)。 */
    private fun withChunkQuery(urls: List<String>, index: Int): String {
        val u = urls.getOrNull(minOf(index, urls.size - 1))
            ?: throw UploadException(null, RetryDisposition.PERMANENT, "分片 URL 缺失(index=$index)")
        return u.toHttpUrlOrNull()
            ?.newBuilder()?.addQueryParameter("chunk", index.toString())?.build()?.toString()
            ?: "$u?chunk=$index"
    }

    private fun presignedUrl(urls: List<String>, index: Int): String =
        urls.getOrNull(index)
            ?: throw UploadException(null, RetryDisposition.PERMANENT, "预签名 URL 缺失(index=$index)")

    private fun totalParts(chunkSize: Long, sizeBytes: Long): Int =
        ceil(sizeBytes.toDouble() / chunkSize.coerceAtLeast(1)).toInt().coerceAtLeast(1)

    private fun chunkBody(source: ChunkSource, offset: Long, length: Int): RequestBody =
        object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaTypeOrNull()
            override fun contentLength() = length.toLong()
            override fun writeTo(sink: okio.BufferedSink) {
                source.open(offset, length).use { input ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        sink.write(buf, 0, n)
                    }
                }
            }
        }

    private fun jsonString(s: String): String = JsonPrimitive(s).toString()

    private fun JsonObject.string(vararg keys: String): String? =
        keys.firstNotNullOfOrNull { k -> (this[k] as? JsonPrimitive)?.contentOrNull }

    private fun JsonObject.long(vararg keys: String): Long? =
        keys.firstNotNullOfOrNull { k -> (this[k] as? JsonPrimitive)?.longOrNull }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { runCatching { cancel() } }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                cont.resume(response) { response.close() }
            }
        })
    }

    companion object {
        /** 会话未返回 chunk_size 时的兜底分片大小(8MB)。 */
        const val DEFAULT_CHUNK_SIZE = 8L * 1024 * 1024
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaTypeOrNull()
    }
}

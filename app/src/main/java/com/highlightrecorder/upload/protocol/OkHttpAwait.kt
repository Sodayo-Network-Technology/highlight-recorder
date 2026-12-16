package com.highlightrecorder.upload.protocol

import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.Response

/** [awaitText] 的结果：状态码、响应头、已读完的正文。 */
internal class TextResponse(val code: Int, val headers: Headers, val text: String)

/**
 * 发起一次调用，并把「读响应体 + 关闭响应」整体留在 OkHttp 自己的线程上，再以 [TextResponse] 恢复调用方。
 *
 * D-102（DEFECT-D102-1）：此前的写法是收到响应头就恢复调用方，由调用方线程读正文并关闭响应。
 * 配对运行在主线程：服务端以「用完即关」的连接应答时（Connection: close / HTTP/1.0），关闭这条不可
 * 复用的 TLS 连接会在主线程上发起网络操作 → NetworkOnMainThreadException——而服务端此时已经激活设备、
 * 签发了令牌，配对码也已消耗，客户端却只能报「配对失败」。正文晚于响应头到达时同样会在主线程读 socket。
 * 受限鉴权探测与改投前的落件核实（目录列表）也会从主线程发起，所以协议层与配对层共用这一处。
 */
internal suspend fun Call.awaitText(): TextResponse = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { runCatching { cancel() } }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            val outcome = runCatching {
                response.use { TextResponse(it.code, it.headers, it.body?.string().orEmpty()) }
            }
            if (cont.isActive) outcome.fold({ cont.resume(it) }, { cont.resumeWithException(it) })
        }
    })
}

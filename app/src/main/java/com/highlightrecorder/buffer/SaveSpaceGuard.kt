package com.highlightrecorder.buffer

/**
 * 保存落盘前的空间守卫与失败文案（纯函数，便于 JVM 单测）。
 *
 * 背景：MediaStore insert/openFileDescriptor/MediaMuxer 在存储不足时抛出的
 * 是英文系统异常（"No space left on device"/"MediaStore insert failed"），
 * 直接透到通知栏员工看不懂。这里统一判断剩余空间并给出可操作中文提示；
 * 无法读取剩余空间时（available<0）不阻断保存，交由写入异常兜底。
 */
object SaveSpaceGuard {

    /** MP4 封装头/索引与 MediaStore 元数据的余量（远大于实际需要，留足安全阀）。 */
    const val HEADROOM_BYTES: Long = 32L * 1024 * 1024

    fun requiredBytes(payloadBytes: Long): Long =
        payloadBytes.coerceAtLeast(0L) + HEADROOM_BYTES

    /** 空间不足返回可操作文案；足够或无法读取（<0）返回 null。 */
    fun shortfallMessage(requiredBytes: Long, availableBytes: Long): String? {
        if (availableBytes < 0 || availableBytes >= requiredBytes) return null
        return "存储空间不足：本次保存预计需要 ${mb(requiredBytes)} MB，当前可用 ${mb(availableBytes)} MB。请清理空间后重试。"
    }

    /** 写入阶段异常 → 中文可操作文案（保留异常类型便于支持排障）。 */
    fun writeFailureMessage(t: Throwable): String {
        val chain = generateSequence(t) { it.cause }
            .joinToString(" ") { it.message ?: "" }
        val outOfSpace = Regex(
            "ENOSPC|No space left|Disk full|not enough space",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(chain)
        return if (outOfSpace) {
            "存储空间不足，保存失败。请清理空间后重试。"
        } else {
            "保存失败（${t.javaClass.simpleName}）：${t.message ?: "无详情"}"
        }
    }

    private fun mb(bytes: Long): Long =
        (bytes / (1024L * 1024L)).coerceAtLeast(1L)
}

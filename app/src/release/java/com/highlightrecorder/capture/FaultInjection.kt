package com.highlightrecorder.capture

/**
 * release 变体的故障注入占位：不包含任何实际注入能力（无系统属性读取、无丢弃逻辑）。
 * 与 debug 变体同名同 API，调用点无需分支；发布构建中该能力不存在。
 */
object FaultInjection {
    fun refresh() = Unit
    fun shouldDropVideoOutput(): Boolean = false
    fun saveWriteDelayMs(): Long = 0L
    fun onEncoderRestarted() = Unit
}

package com.highlightrecorder.testing

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/**
 * JVM 单测用 DataStore 替身:默认正常持久化变换结果,可按需注入读/写失败
 * (模拟 EACCES/ENOSPC 等 I/O 错误与文件损坏)。供上传设置与录制设置的回归测试共用。
 *
 * @param failReadsFirst 前 N 次收集 `data` 抛出 [IOException](模拟瞬时 I/O 失败),
 *   之后恢复正常读取;默认 0 = 从不失败。用于验证「可恢复失败 → 重新订阅后恢复真实值」。
 *   显式 [readFailure] 优先,且对每次收集都生效。
 */
class FakeDataStore(
    initial: Preferences = emptyPreferences(),
    private val readFailure: Throwable? = null,
    private val writeFailure: Throwable? = null,
    private val failReadsFirst: Int = 0,
) : DataStore<Preferences> {

    private val state = MutableStateFlow(initial)
    private val readAttempts = AtomicInteger(0)

    override val data: Flow<Preferences> = flow {
        val attempt = readAttempts.getAndIncrement()
        val failure = readFailure
            ?: if (attempt < failReadsFirst) {
                IOException("transient read failure #${attempt + 1}")
            } else {
                null
            }
        if (failure != null) throw failure
        emitAll(state)
    }

    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
        writeFailure?.let { throw it }
        val next = transform(state.value)
        state.value = next
        return next
    }
}

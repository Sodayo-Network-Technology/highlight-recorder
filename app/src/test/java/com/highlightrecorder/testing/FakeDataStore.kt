package com.highlightrecorder.testing

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow

/**
 * JVM 单测用 DataStore 替身:默认正常持久化变换结果,可按需注入读/写失败
 * (模拟 EACCES/ENOSPC 等 I/O 错误与文件损坏)。供上传设置与录制设置的回归测试共用。
 */
class FakeDataStore(
    initial: Preferences = emptyPreferences(),
    private val readFailure: Throwable? = null,
    private val writeFailure: Throwable? = null,
) : DataStore<Preferences> {

    private val state = MutableStateFlow(initial)

    override val data: Flow<Preferences> = readFailure?.let { failure ->
        flow { throw failure }
    } ?: state

    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
        writeFailure?.let { throw it }
        val next = transform(state.value)
        state.value = next
        return next
    }
}

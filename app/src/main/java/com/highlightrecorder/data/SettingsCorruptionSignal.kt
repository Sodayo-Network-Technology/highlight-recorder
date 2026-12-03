package com.highlightrecorder.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * 进程级「设置文件损坏已被重置为默认值」信号源。
 *
 * 背景:[ReplaceFileCorruptionHandler](已由 I-12 引入)静默把损坏文件重置为空
 * preferences,之后 `data` 流发出的是合法默认值——既不向外冒
 * CorruptionException,也不会触发 repo.readErrors,UI 无从感知「设置被重置」。
 * 损坏 handler 触发时向此对象上报,设置页据此显示提示(重置行为本身不变)。
 *
 * 信号进程内单调累积(重置事实在进程生命周期内持续成立),不做自动消失。
 */
object SettingsCorruptionSignal {

    /** 哪个设置存储被损坏重置。 */
    enum class Store { RECORDING, UPLOAD }

    private val _stores = MutableStateFlow(emptySet<Store>())
    val stores: StateFlow<Set<Store>> = _stores

    /** 损坏 handler 调用;线程安全(可能在 DataStore IO 线程)。 */
    fun report(store: Store) {
        // 原子累加:_stores.value = _stores.value + store 是非原子读改写,
        // 录制/上传并发上报会互相覆盖;update 用 CAS 循环保证两者都保留。
        _stores.update { it + store }
    }

    /** 仅测试隔离用:清空累积信号。生产代码不得调用。 */
    fun clear() {
        _stores.value = emptySet()
    }
}

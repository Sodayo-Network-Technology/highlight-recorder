package com.highlightrecorder.data

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 「设置文件损坏已被重置」进程级信号的行为回归:
 * 两个存储(RECORDING/UPLOAD)各自上报、互不覆盖,重复上报幂等。
 */
class SettingsCorruptionSignalTest {

    @Before
    fun setUp() {
        SettingsCorruptionSignal.clear()
    }

    @Test
    fun initial_hasNoSignal() {
        assertTrue(
            "初始状态不得有任何重置信号",
            SettingsCorruptionSignal.stores.value.isEmpty(),
        )
    }

    @Test
    fun report_accumulatesAcrossStores() {
        SettingsCorruptionSignal.report(SettingsCorruptionSignal.Store.RECORDING)

        assertEquals(
            "录制侧上报后信号应包含 RECORDING",
            setOf(SettingsCorruptionSignal.Store.RECORDING),
            SettingsCorruptionSignal.stores.value,
        )

        SettingsCorruptionSignal.report(SettingsCorruptionSignal.Store.UPLOAD)

        assertEquals(
            "上传侧上报必须累加,不得覆盖 RECORDING",
            setOf(
                SettingsCorruptionSignal.Store.RECORDING,
                SettingsCorruptionSignal.Store.UPLOAD,
            ),
            SettingsCorruptionSignal.stores.value,
        )
    }

    @Test
    fun report_isIdempotentPerStore() {
        SettingsCorruptionSignal.report(SettingsCorruptionSignal.Store.RECORDING)
        SettingsCorruptionSignal.report(SettingsCorruptionSignal.Store.RECORDING)

        assertEquals(
            "同一存储重复上报(如多次读取均遇损坏)不得改变信号集合",
            setOf(SettingsCorruptionSignal.Store.RECORDING),
            SettingsCorruptionSignal.stores.value,
        )
    }

    @Test
    fun uploadAlone_doesNotImplyRecording() {
        SettingsCorruptionSignal.report(SettingsCorruptionSignal.Store.UPLOAD)

        assertFalse(
            "上传侧信号不得误标录制侧",
            SettingsCorruptionSignal.stores.value.contains(SettingsCorruptionSignal.Store.RECORDING),
        )
    }

    /**
     * Codex review P2 回归守卫:录制与上传两个 DataStore 的损坏 handler 在各自
     * IO 线程并发上报时,RECORDING/UPLOAD 必须都保留——非原子的读改写会让后写者
     * 用同一旧值覆盖先写者,导致设置页永久缺少某一侧的重置提示。
     *
     * 两个协程用 [CountDownLatch] 对齐起跑,在 [Dispatchers.Default] 上并发执行;
     * 竞态窗口极小,故重复 [ROUNDS] 轮,每轮 clear() 后重新并发上报。
     */
    @Test
    fun concurrentReports_accumulateBothStoresWithoutLostUpdate() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            repeat(ROUNDS) { round ->
                SettingsCorruptionSignal.clear()
                val startGate = CountDownLatch(1)
                val done = CountDownLatch(2)
                scope.launch {
                    startGate.await()
                    SettingsCorruptionSignal.report(SettingsCorruptionSignal.Store.RECORDING)
                    done.countDown()
                }
                scope.launch {
                    startGate.await()
                    SettingsCorruptionSignal.report(SettingsCorruptionSignal.Store.UPLOAD)
                    done.countDown()
                }
                startGate.countDown()

                assertTrue(
                    "第 $round 轮并发上报未在超时内完成",
                    done.await(10, TimeUnit.SECONDS),
                )
                assertEquals(
                    "第 $round 轮并发上报后必须同时保留 RECORDING 与 UPLOAD" +
                        "(非原子读改写会丢失后写者),实际: ${SettingsCorruptionSignal.stores.value}",
                    setOf(
                        SettingsCorruptionSignal.Store.RECORDING,
                        SettingsCorruptionSignal.Store.UPLOAD,
                    ),
                    SettingsCorruptionSignal.stores.value,
                )
            }
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        /** 迭代轮数:单次窗口极窄,靠轮数累积命中概率。 */
        const val ROUNDS = 5000
    }
}

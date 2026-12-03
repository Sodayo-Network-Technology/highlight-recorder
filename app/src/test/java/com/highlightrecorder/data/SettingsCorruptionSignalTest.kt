package com.highlightrecorder.data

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
}

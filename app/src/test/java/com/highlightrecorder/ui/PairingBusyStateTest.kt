package com.highlightrecorder.ui

import com.highlightrecorder.upload.UploadSettings
import com.highlightrecorder.upload.UploadSettingsAccess
import com.highlightrecorder.upload.UploadSettingsUpdateResult
import com.highlightrecorder.upload.auth.PairingCode
import com.highlightrecorder.upload.auth.PairingCoordinator
import com.highlightrecorder.upload.auth.PairingResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D-120 #5：UploadViewModel.pair 的纯 Kotlin 执行部分。
 * 断言 busy 在成功、拒绝（保存凭据失败）、未预期异常、协程取消时都能复位，
 * 且失败时不触发成功回调（不激活身份、不恢复旧队列）。不接触真实 Keystore。
 */
class PairingBusyStateTest {

    private val address = "https://drive.example.com"

    private fun settingsRepo(): UploadSettingsAccess = object : UploadSettingsAccess {
        private var current = UploadSettings(serverUrl = "")
        override suspend fun update(transform: (UploadSettings) -> UploadSettings): UploadSettingsUpdateResult {
            current = transform(current)
            return UploadSettingsUpdateResult.Success
        }

        override suspend fun snapshot(): UploadSettings = current
    }

    private fun result() = PairingResult(
        token = "sdkt_test",
        deviceId = 42L,
        expiresAtMs = Long.MAX_VALUE,
        ingestUri = "cloudreve://my/x",
        scope = null,
        ingestTargetId = "v1:" + "a".repeat(64),
        ingestTargetLabel = "岗位",
    )

    private fun coordinator(save: (PairingResult, okhttp3.HttpUrl, String) -> Unit) = PairingCoordinator(
        settingsRepo = settingsRepo(),
        exchangeAt = { _, _, _ -> result() },
        save = save,
    )

    @Test
    fun `credential save failure resets busy and shows the actionable rejection`() = runTest {
        val state = MutableStateFlow(UploadViewModel.PairUiState())
        var successCalled = 0
        executePairing(
            state = state,
            coordinator = coordinator { _, _, _ -> throw IllegalStateException("keystore unavailable (test)") },
            pairCode = "0a1b2c3d4e",
            deviceName = "test-phone",
            typedAddress = address,
            onSuccess = { successCalled++ },
        )

        assertFalse("busy must be reset after save failure", state.value.busy)
        assertNotNull("error shown to user", state.value.error)
        assertTrue(state.value.error!!.contains("配对未完成"))
        assertTrue(state.value.error!!.contains("重新"))
        assertEquals("success path (pair state refresh/queue resume) must not run", 0, successCalled)
    }

    @Test
    fun `success resets busy and runs the success callback once`() = runTest {
        val state = MutableStateFlow(UploadViewModel.PairUiState())
        var successCalled = 0
        executePairing(
            state = state,
            coordinator = coordinator { _, _, _ -> },
            pairCode = "0a1b2c3d4e",
            deviceName = "test-phone",
            typedAddress = address,
            onSuccess = { successCalled++ },
        )

        assertFalse(state.value.busy)
        assertNull(state.value.error)
        assertEquals(1, successCalled)
    }

    @Test
    fun `unexpected exception resets busy and does not escape`() = runTest {
        val state = MutableStateFlow(UploadViewModel.PairUiState())
        val breakingRepo = object : UploadSettingsAccess {
            override suspend fun update(transform: (UploadSettings) -> UploadSettings): UploadSettingsUpdateResult =
                throw IllegalStateException("datastore exploded (test)")

            override suspend fun snapshot(): UploadSettings = UploadSettings()
        }
        val c = PairingCoordinator(
            settingsRepo = breakingRepo,
            exchangeAt = { _, _, _ -> throw AssertionError("must not exchange") },
            save = { _, _, _ -> },
        )
        var successCalled = 0
        executePairing(
            state = state,
            coordinator = c,
            pairCode = "0a1b2c3d4e",
            deviceName = "test-phone",
            typedAddress = address,
            onSuccess = { successCalled++ },
        )

        assertFalse(state.value.busy)
        assertNotNull(state.value.error)
        assertEquals(0, successCalled)
    }

    @Test
    fun `cancellation during save resets busy and propagates`() = runTest {
        val state = MutableStateFlow(UploadViewModel.PairUiState())
        var successCalled = 0
        val thrown = runCatching {
            executePairing(
                state = state,
                coordinator = coordinator { _, _, _ -> throw CancellationException("cancelled (test)") },
                pairCode = "0a1b2c3d4e",
                deviceName = "test-phone",
                typedAddress = address,
                onSuccess = { successCalled++ },
            )
        }.exceptionOrNull()

        assertTrue("cancellation must propagate", thrown is CancellationException)
        assertFalse("busy must be reset on cancellation", state.value.busy)
        assertEquals(0, successCalled)
    }

    @Test
    fun `normalization precondition uses the shared pairing code rule`() {
        assertEquals("0a1b2c3d4e", PairingCode.normalize(" 0A1B2C3D4E "))
    }
}

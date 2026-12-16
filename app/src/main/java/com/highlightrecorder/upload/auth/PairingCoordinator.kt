package com.highlightrecorder.upload.auth

import com.highlightrecorder.upload.UploadSettingsAccess
import com.highlightrecorder.upload.UploadSettingsUpdateResult
import com.highlightrecorder.upload.BaseUrlValidator
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl

/**
 * 配对码规范（与 Drive 端签发逻辑一致）：5 字节随机数的十六进制前 10 位，
 * 即 `[0-9a-f]{10}`，5 分钟有效。客户端只在完整且合法时才允许提交兑换。
 */
object PairingCode {
    const val LENGTH = 10
    private val PATTERN = Regex("^[0-9a-f]{10}$")

    /** 去空白并转小写；不是完整的 10 位十六进制码时返回 null（不猜测、不截断）。 */
    fun normalize(raw: String): String? {
        val c = raw.filterNot { it.isWhitespace() }.lowercase()
        return if (PATTERN.matches(c)) c else null
    }

    fun looksComplete(raw: String): Boolean = normalize(raw) != null
}

/**
 * 设备配对编排（D-96，纯 Kotlin，JVM 可测）。
 *
 * 兑换地址必须是「用户此刻在输入框里看到并提交的那个地址」，且已经**落盘**：
 *  1. 先把输入的地址原样写入设置并确认写入成功；写失败 → 不向任何站点兑换
 *         （尤其不会退回旧地址去兑换新码）；
 *  2. 再读回持久化地址，与刚校验过的地址逐字比对；不一致 → 不兑换；
 *  3. 只用读回并核对过的地址兑换配对码。
 * 配对码只经参数传递，不进日志、不进持久化 UI 状态。
 */
class PairingCoordinator(
    private val settingsRepo: UploadSettingsAccess,
    /** 用给定地址兑换配对码；生产实现是 [DevicePairingClient.exchange]。 */
    private val exchangeAt: suspend (base: HttpUrl, code: String, deviceName: String) -> PairingResult,
    /** 兑换成功后保存凭据与目标快照（生产实现是 DeviceTokenStore.save）。 */
    private val save: (result: PairingResult, base: HttpUrl, deviceName: String) -> Unit,
) {
    enum class Reason {
        /** 配对码不是完整的 10 位十六进制。 */
        BAD_CODE,

        /** 设备名为空或超过 64 字符。 */
        BAD_DEVICE_NAME,

        /** 输入的云盘地址不合法（仅 https 公网；隔离 debug 构建另有旁路）。 */
        BAD_ADDRESS,

        /** 地址写入设置失败：不向任何站点兑换。 */
        ADDRESS_NOT_SAVED,

        /** 读回的持久化地址与刚提交的地址不一致：不兑换。 */
        ADDRESS_MISMATCH,

        /** 已向核对过的地址发起兑换，但被服务端或网络拒绝。 */
        EXCHANGE_FAILED,

        /** 服务端已接受配对，但本机保存凭据失败：不激活、不重试兑换，提示重新配对。 */
        CREDENTIAL_SAVE_FAILED,
    }

    sealed class Outcome {
        data class Success(val result: PairingResult, val base: HttpUrl) : Outcome()

        data class Rejected(val reason: Reason, val message: String) : Outcome()
    }

    suspend fun pair(rawCode: String, deviceName: String, typedAddress: String): Outcome {
        val code = PairingCode.normalize(rawCode)
            ?: return Outcome.Rejected(Reason.BAD_CODE, "配对码应为完整的 10 位（数字和字母 a–f）")
        val name = deviceName.trim()
        if (name.isEmpty() || name.length > 64) {
            return Outcome.Rejected(Reason.BAD_DEVICE_NAME, "请填写设备名称（最多 64 个字符），须与网页端一致")
        }
        val typed = BaseUrlValidator.validate(typedAddress)
            ?: return Outcome.Rejected(Reason.BAD_ADDRESS, "云盘地址无效：仅允许 https 公网地址")

        val savedOk = when (val r = settingsRepo.update { it.copy(serverUrl = typedAddress) }) {
            is UploadSettingsUpdateResult.Failure -> false
            UploadSettingsUpdateResult.Success -> true
        }
        if (!savedOk) {
            return Outcome.Rejected(
                Reason.ADDRESS_NOT_SAVED,
                "云盘地址未能保存（存储不可写），本次没有发起配对；请检查手机存储后重试",
            )
        }
        val persisted = BaseUrlValidator.validate(settingsRepo.snapshot().serverUrl)
        if (persisted == null || !sameAddress(persisted, typed)) {
            return Outcome.Rejected(
                Reason.ADDRESS_MISMATCH,
                "保存后的云盘地址与刚填写的不一致，本次没有发起配对；请重新填写后再试",
            )
        }

        val result = try {
            exchangeAt(persisted, code, name)
        } catch (c: CancellationException) {
            throw c
        } catch (e: PairingException) {
            return Outcome.Rejected(Reason.EXCHANGE_FAILED, e.message ?: "配对被拒绝")
        } catch (e: Exception) {
            return Outcome.Rejected(Reason.EXCHANGE_FAILED, "配对失败：${e.message ?: e.javaClass.simpleName}")
        }
        try {
            save(result, persisted, name)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            // D-120 #5：服务端已接受但本机凭据未能落盘（Keystore/加密异常）。
            // DeviceTokenStore.save 先完成加密再单批写入，抛错时不会留下半写入身份；
            // 地址已在兑换前按设计落盘，但未激活任何凭据。不重试已消耗的兑换码，
            // 也不返回 Success，由用户用新码重试或重新生成配对码。
            return Outcome.Rejected(
                Reason.CREDENTIAL_SAVE_FAILED,
                "配对未完成：本机保存凭据失败，请重试或重新生成配对码",
            )
        }
        return Outcome.Success(result, persisted)
    }

    private fun sameAddress(a: HttpUrl, b: HttpUrl): Boolean =
        a.toString().trimEnd('/') == b.toString().trimEnd('/')
}

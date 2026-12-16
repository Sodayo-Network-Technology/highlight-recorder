package com.highlightrecorder.upload.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.highlightrecorder.upload.PairedUploadSnapshot
import com.highlightrecorder.upload.UploadTarget
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 设备配对凭据存储:sdkt_ Token 经 Android Keystore AES-GCM 加密后落 SharedPreferences,
 * 密钥不出安全硬件(对接交接单 §3:Token 不进 URL、撤销/过期即失效)。
 */
class DeviceTokenStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("device_pairing", Context.MODE_PRIVATE)

    /** 解密失败/未配对返回 null(调用方视为未配对)。 */
    fun token(): String? = synchronized(PAIR_LOCK) { tokenLocked() }

    private fun tokenLocked(): String? = runCatching {
        val ct = prefs.getString(KEY_TOKEN_CT, null) ?: return null
        val raw = Base64.decode(ct, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, raw, 0, GCM_IV_LEN))
        String(cipher.doFinal(raw, GCM_IV_LEN, raw.size - GCM_IV_LEN))
    }.getOrNull()

    /**
     * PATCH-APK-03：token 与「配对时已验证的 base + 服务端 ingest_target_id」
     * 在同一个 prefs.edit() 批次提交（同一锁内），避免并发配对出现
     * token 与 target 不匹配的中间态。base/id 缺失 = 未知目标（不用当前设置补）。
     */
    fun save(
        token: String,
        deviceId: Long,
        ingestUri: String?,
        expiresAtMs: Long,
        pairBase: String? = null,
        ingestTargetId: String? = null,
        ingestTargetLabel: String? = null,
        deviceName: String? = null,
    ) = synchronized(PAIR_LOCK) {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val ct = cipher.iv + cipher.doFinal(token.toByteArray())
        prefs.edit()
            .putString(KEY_TOKEN_CT, Base64.encodeToString(ct, Base64.NO_WRAP))
            .putLong(KEY_DEVICE_ID, deviceId)
            .putString(KEY_INGEST_URI, ingestUri)
            .putLong(KEY_EXPIRES_AT, expiresAtMs)
            .putLong(KEY_PAIRED_AT, System.currentTimeMillis())
            .putString(KEY_PAIR_BASE, pairBase)
            .putString(KEY_INGEST_TARGET_ID, ingestTargetId)
            .putString(KEY_INGEST_TARGET_LABEL, ingestTargetLabel)
            .putString(KEY_DEVICE_NAME, deviceName?.trim()?.takeIf { it.isNotEmpty() })
            .apply()
        Unit
    }

    fun clear() = synchronized(PAIR_LOCK) {
        prefs.edit().clear().apply()
        Unit
    }

    /**
     * 一次读取「不可变配对快照」（token/base/target/uri/deviceId 同锁同批）。
     * 旧数据缺 base 或 target id → null（调用方按「未验证目标」处理），
     * 绝不用 settings 当前值补成可信身份。
     */
    fun uploadSnapshot(): PairedUploadSnapshot? = synchronized(PAIR_LOCK) {
        val t = tokenLocked() ?: return@synchronized null
        val b = prefs.getString(KEY_PAIR_BASE, null) ?: return@synchronized null
        val id = prefs.getString(KEY_INGEST_TARGET_ID, null) ?: return@synchronized null
        val uri = prefs.getString(KEY_INGEST_URI, null) ?: return@synchronized null
        val target = UploadTarget(b, id, prefs.getString(KEY_INGEST_TARGET_LABEL, null))
        PairedUploadSnapshot(target, uri, t, deviceId(), deviceName()).takeIf { it.usable() }
    }

    /** 配对时使用的设备名；旧数据未记录时返回 null（UI 不得用机型冒充）。 */
    fun deviceName(): String? = prefs.getString(KEY_DEVICE_NAME, null)?.takeIf { it.isNotBlank() }

    fun isPaired(): Boolean = token() != null

    /**
     * PATCH-APK-03b：是否存在任何配对凭据记录（含旧 token/解密失败/缺身份字段）。
     * 用途：区分「从未配对」与「曾配对但快照不可用」——后者禁止开发静态令牌旁路。
     */
    fun hasCredentialRecord(): Boolean = synchronized(PAIR_LOCK) {
        prefs.contains(KEY_TOKEN_CT) || prefs.contains(KEY_DEVICE_ID) ||
            prefs.contains(KEY_PAIR_BASE) || prefs.contains(KEY_INGEST_TARGET_ID)
    }

    fun deviceId(): Long = prefs.getLong(KEY_DEVICE_ID, -1L)

    /** 配对授予的上传目录(如 cloudreve://my/移动端取证),空则回退设置页目录。 */
    fun ingestUri(): String? = prefs.getString(KEY_INGEST_URI, null)?.takeIf { it.isNotBlank() }

    fun expiresAtMs(): Long = prefs.getLong(KEY_EXPIRES_AT, 0L)

    fun pairedAtMs(): Long = prefs.getLong(KEY_PAIRED_AT, 0L)

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    companion object {
        /** 同一 store 实例/多实例间的配对写入/读取互斥（进程内）。 */
        private val PAIR_LOCK = Any()
        private const val KEY_ALIAS = "sodayo_device_token"
        private const val TRANSFORM = "AES/GCM/NoPadding"
        private const val GCM_IV_LEN = 12
        private const val KEY_TOKEN_CT = "token_ct"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_INGEST_URI = "ingest_uri"
        private const val KEY_EXPIRES_AT = "expires_at"
        private const val KEY_PAIRED_AT = "paired_at"
        private const val KEY_PAIR_BASE = "pair_base"
        private const val KEY_INGEST_TARGET_ID = "ingest_target_id"
        private const val KEY_INGEST_TARGET_LABEL = "ingest_target_label"
        private const val KEY_DEVICE_NAME = "device_name"
    }
}

package com.example.traework2api

import android.util.Base64
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 账号备份的**可选密码加密**信封（纯本地、无新依赖）。
 *
 * 明文备份仍是原格式；勾选加密时把整份明文 JSON 用密码派生密钥加密后包一层：
 * `{format:"traework2api-accounts-encrypted", version:1, kdf:"PBKDF2WithHmacSHA256",
 *   iterations, salt, nonce, ciphertext}`
 * 导入端按 `format` 自动识别并提示输入密码。密码错误/文件损坏统一报「密码错误或文件损坏」。
 */
object BackupCrypto {
    const val ENVELOPE_FORMAT = "traework2api-accounts-encrypted"
    const val ENVELOPE_VERSION = 1
    const val KDF = "PBKDF2WithHmacSHA256"
    const val DEFAULT_ITERATIONS = 120_000
    internal const val MIN_ITERATIONS = 10_000
    internal const val MAX_ITERATIONS = 1_000_000
    const val MIN_PASSWORD_CHARS = 6
    private const val SALT_BYTES = 16
    private const val NONCE_BYTES = 12
    private const val KEY_BITS = 256

    fun isEncrypted(text: String): Boolean =
        runCatching { JSONObject(text).optString("format") == ENVELOPE_FORMAT }.getOrDefault(false)

    /** 加密明文备份；密码至少 [MIN_PASSWORD_CHARS] 位。返回加密信封 JSON。 */
    fun encrypt(plainJson: String, password: String, iterations: Int = DEFAULT_ITERATIONS): String {
        require(password.length >= MIN_PASSWORD_CHARS) { "密码至少 $MIN_PASSWORD_CHARS 位" }
        require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) { "迭代次数超出范围" }
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val nonce = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
        val key = deriveKey(password, salt, iterations)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        val ciphertext = cipher.doFinal(plainJson.toByteArray(StandardCharsets.UTF_8))
        return JSONObject()
            .put("format", ENVELOPE_FORMAT)
            .put("version", ENVELOPE_VERSION)
            .put("kdf", KDF)
            .put("iterations", iterations)
            .put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .put("nonce", Base64.encodeToString(nonce, Base64.NO_WRAP))
            .put("ciphertext", Base64.encodeToString(ciphertext, Base64.NO_WRAP))
            .toString(2)
    }

    /**
     * 解密信封，返回原始明文 JSON。
     * @throws IllegalArgumentException 信封格式非法、密码错误或密文损坏（不泄露是哪一种给攻击者，
     * 但格式错误会明确说文件格式不对，便于用户区分选错文件）。
     */
    fun decrypt(envelopeJson: String, password: String): String {
        val root = try {
            JSONObject(envelopeJson)
        } catch (_: Exception) {
            throw IllegalArgumentException("不是有效的加密备份文件")
        }
        if (root.optString("format") != ENVELOPE_FORMAT) throw IllegalArgumentException("不是加密备份文件")
        if (root.optInt("version", 0) != ENVELOPE_VERSION) throw IllegalArgumentException("备份版本不支持")
        if (root.optString("kdf") != KDF) throw IllegalArgumentException("备份加密算法不支持")
        val iterations = root.optInt("iterations", 0)
        if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) throw IllegalArgumentException("备份参数异常")
        val salt = decodeB64(root.optString("salt", ""))
        val nonce = decodeB64(root.optString("nonce", ""))
        val ciphertext = decodeB64(root.optString("ciphertext", ""))
        if (salt.size != SALT_BYTES || nonce.size != NONCE_BYTES || ciphertext.isEmpty()) {
            throw IllegalArgumentException("备份文件损坏")
        }
        val key = deriveKey(password, salt, iterations)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
        } catch (_: AEADBadTagException) {
            throw IllegalArgumentException("密码错误或文件损坏")
        } catch (_: GeneralSecurityException) {
            throw IllegalArgumentException("密码错误或文件损坏")
        }
    }

    private fun decodeB64(s: String): ByteArray =
        try { Base64.decode(s, Base64.NO_WRAP) } catch (_: Exception) { ByteArray(0) }

    private fun deriveKey(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, KEY_BITS)
        try {
            return SecretKeyFactory.getInstance(KDF).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    internal fun selfCheck() {
        val plain = JSONObject()
            .put("format", TraeAuthStore.EXPORT_FORMAT).put("version", 1)
            .put("accounts", org.json.JSONArray().put(JSONObject()
                .put("uid", "1234567890123456").put("accessToken", "secret-access-token")
                .put("refreshToken", "secret-refresh-token")))
            .toString()
        check(!isEncrypted(plain)) { "自检失败：明文备份不应被识别为加密文件" }
        val env = encrypt(plain, "test-pass-123", MIN_ITERATIONS)
        check(isEncrypted(env) && env.contains(ENVELOPE_FORMAT) && !env.contains("secret-access-token") &&
            !env.contains("1234567890123456")) {
            "自检失败：加密信封应隐藏明文内容且可被识别"
        }
        check(decrypt(env, "test-pass-123") == plain) { "自检失败：加密备份往返应还原原文" }
        val wrong = runCatching { decrypt(env, "wrong-pass-123") }.exceptionOrNull()
        check(wrong is IllegalArgumentException && wrong.message == "密码错误或文件损坏") {
            "自检失败：错误密码应报密码错误或文件损坏，得到 $wrong"
        }
        val tampered = env.replace("A", "B", ignoreCase = false)
        check(runCatching { decrypt(tampered, "test-pass-123") }.isFailure || tampered == env) {
            "自检失败：密文被改动应校验失败"
        }
        check(runCatching { encrypt(plain, "short", MIN_ITERATIONS) }.isFailure) {
            "自检失败：少于 $MIN_PASSWORD_CHARS 位密码应被拒绝"
        }
        check(runCatching { decrypt("not json", "test-pass-123") }.isFailure &&
            runCatching { decrypt(plain, "test-pass-123") }.isFailure) {
            "自检失败：非法/非加密文件应被拒绝"
        }
    }
}
